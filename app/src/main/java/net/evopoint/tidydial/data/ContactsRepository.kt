package net.evopoint.tidydial.data

import android.Manifest
import android.accounts.AccountManager
import android.content.ContentProviderOperation
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.database.ContentObserver
import android.database.Cursor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import net.evopoint.tidydial.R
import net.evopoint.tidydial.model.AccountInfo
import net.evopoint.tidydial.model.AppChat
import net.evopoint.tidydial.model.CallOption
import net.evopoint.tidydial.model.FormatConfig
import net.evopoint.tidydial.model.PhoneEntry
import net.evopoint.tidydial.model.PhoneRow
import java.text.Collator
import java.util.Locale

sealed interface LoadResult {
    /**
     * @property entries numbers outside excluded accounts, sorted by contact name.
     * @property accounts every account type on the device with its count before exclusion.
     */
    data class Success(
        val entries: List<PhoneEntry>,
        val accounts: List<AccountInfo>,
    ) : LoadResult

    data object PermissionDenied : LoadResult

    data class Error(val cause: Throwable) : LoadResult
}

/**
 * @property updated rows written.
 * @property skippedChanged rows left alone because their number changed (or the row was deleted)
 *   since it was loaded.
 * @property failed rows the provider refused to write.
 * @property journal the changes that were written, as `before -> after`.
 * @property permissionRevoked the contacts permission was lost during the run.
 * @property skippedIds `dataId`s counted in [skippedChanged].
 * @property failedIds `dataId`s whose write threw for a reason other than losing the permission. A
 *   failed batch can commit some rows before it throws, so these may already hold the new value.
 *   Rows refused or never attempted because the permission was lost are in none of [journal],
 *   [skippedIds] and [failedIds].
 */
data class UpdateResult(
    val updated: Int,
    val skippedChanged: Int,
    val failed: Int,
    val journal: List<JournalEntry>,
    val permissionRevoked: Boolean = false,
    val skippedIds: Set<Long> = emptySet(),
    val failedIds: Set<Long> = emptySet(),
)

sealed interface PhoneRowsResult {
    data class Success(val rows: List<PhoneRow>) : PhoneRowsResult

    data object PermissionDenied : PhoneRowsResult

    data class Error(val cause: Throwable) : PhoneRowsResult
}

typealias ProgressCallback = suspend (done: Int, total: Int) -> Unit

interface ContactsDataSource {
    suspend fun load(config: FormatConfig): LoadResult

    /**
     * Loads contacts with optional per-row ISO country overrides (`dataId -> countryIso`).
     * Overrides equal to [FormatConfig.countryIso] are ignored.
     */
    suspend fun load(config: FormatConfig, countryOverrides: Map<Long, String>): LoadResult =
        load(config)

    /** Emits whenever the system contacts provider reports a change. */
    fun observeChanges(): Flow<Unit> = emptyFlow()

    /**
     * Every non-blank phone row of every account, skipped accounts too, with the identity a
     * backup needs to find it again. Sorted by `dataId`.
     */
    suspend fun readPhoneRows(): PhoneRowsResult

    /**
     * Writes `before -> after` with the same optimistic check as [apply]: a row is only written
     * while it still holds `before`. Used to restore numbers from a backup.
     */
    suspend fun write(
        changes: List<JournalEntry>,
        onProgress: ProgressCallback = { _, _ -> },
    ): UpdateResult

    /** Writes `formattedNumber` for every modified entry, unless its number changed since loading. */
    suspend fun apply(
        entries: List<PhoneEntry>,
        onProgress: ProgressCallback = { _, _ -> },
    ): UpdateResult

    /** Reverts a journal (`after -> before`), unless a number changed since it was written. */
    suspend fun restore(
        journal: List<JournalEntry>,
        onProgress: ProgressCallback = { _, _ -> },
    ): UpdateResult

    /**
     * Ways to call [entry]'s number: the phone app first (when the device has one), then the voice
     * and video calls other apps added to the contact for that number, by app name. Reads every
     * account, including skipped ones, and only offers calls TidyDial is allowed to start, or may
     * start once it holds CALL_PHONE (those also carry the app's chat for the number). Never
     * fails: without contacts access it is the phone app alone, and it is empty when nothing can
     * call. [regionIso] reads numbers without a country code.
     */
    suspend fun callOptions(entry: PhoneEntry, regionIso: String): List<CallOption>
}

class AndroidContactsRepository(
    context: Context,
    private val formatter: PhoneNumberFormatter,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ContactsDataSource {

    private val appContext = context.applicationContext
    private val resolver get() = appContext.contentResolver

    override suspend fun load(config: FormatConfig): LoadResult = load(config, emptyMap())

    override suspend fun load(
        config: FormatConfig,
        countryOverrides: Map<Long, String>,
    ): LoadResult {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) return LoadResult.PermissionDenied
        val snapshot = try {
            withContext(ioDispatcher) { readSnapshot() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            return LoadResult.PermissionDenied
        } catch (e: Exception) {
            Log.e(TAG, "Could not read contacts", e)
            return LoadResult.Error(e)
        }
        if (snapshot == null) {
            return LoadResult.Error(IllegalStateException("Contacts provider unavailable"))
        }
        return withContext(defaultDispatcher) { buildResult(snapshot, config, countryOverrides) }
    }

    override fun observeChanges(): Flow<Unit> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(Unit)
            }
        }
        val registered = try {
            resolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, observer)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not observe contact changes", e)
            false
        }
        awaitClose {
            if (registered) resolver.unregisterContentObserver(observer)
        }
    }

    override suspend fun apply(
        entries: List<PhoneEntry>,
        onProgress: ProgressCallback,
    ): UpdateResult {
        val changes = entries
            .filter { it.formattedNumber != it.originalNumber }
            .distinctBy { it.dataId }
            .map { JournalEntry(it.dataId, before = it.originalNumber, after = it.formattedNumber) }
        return execute(changes, onProgress)
    }

    override suspend fun restore(
        journal: List<JournalEntry>,
        onProgress: ProgressCallback,
    ): UpdateResult {
        val changes = journal.map { JournalEntry(it.dataId, before = it.after, after = it.before) }
        return execute(changes, onProgress)
    }

    override suspend fun readPhoneRows(): PhoneRowsResult {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) return PhoneRowsResult.PermissionDenied
        return try {
            withContext(ioDispatcher) { PhoneRowsResult.Success(queryPhoneRows()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            PhoneRowsResult.PermissionDenied
        } catch (e: Exception) {
            Log.e(TAG, "Could not read phone rows", e)
            PhoneRowsResult.Error(e)
        }
    }

    override suspend fun write(
        changes: List<JournalEntry>,
        onProgress: ProgressCallback,
    ): UpdateResult = execute(changes, onProgress)

    override suspend fun callOptions(entry: PhoneEntry, regionIso: String): List<CallOption> {
        // Tablets without telephony may have no phone app at all.
        val phone = listOfNotNull(
            CallOption.Phone(entry.originalNumber).takeIf { appContext.packageManager.canDial(it) },
        )
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) return phone
        val apps = try {
            withContext(ioDispatcher) {
                val numbers = listOf(entry.originalNumber, entry.formattedNumber).distinct()
                resolveCalls(callRowsFor(queryCallData(entry.contactId), numbers, regionIso, formatter))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Dialling needs no permission, so the phone app is still offered.
            Log.w(TAG, "Could not look up call apps", e)
            emptyList()
        }
        return phone + apps
    }

    private fun hasPermission(permission: String): Boolean =
        appContext.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    // region Reading

    private class Row(
        val dataId: Long,
        val rawContactId: Long,
        val contactId: Long,
        val lookupKey: String?,
        val displayName: String?,
        val number: String,
        val type: Int,
        val label: String?,
        var accountType: String,
    )

    private class Snapshot(val rows: List<Row>, val authenticatorLabels: Map<String, String>)

    private suspend fun readSnapshot(): Snapshot? {
        val scopeContext = currentCoroutineContext()
        val cursor = queryPhones() ?: return null
        val rows = ArrayList<Row>(cursor.count.coerceAtLeast(0))
        var hasAccountColumn = true
        cursor.use { c ->
            val idIdx = c.getColumnIndexOrThrow(Phone._ID)
            val rawIdx = c.getColumnIndex(Phone.RAW_CONTACT_ID)
            val contactIdx = c.getColumnIndex(Phone.CONTACT_ID)
            val lookupIdx = c.getColumnIndex(Phone.LOOKUP_KEY)
            val nameIdx = c.getColumnIndex(Phone.DISPLAY_NAME_PRIMARY)
            val numberIdx = c.getColumnIndexOrThrow(Phone.NUMBER)
            val typeIdx = c.getColumnIndex(Phone.TYPE)
            val labelIdx = c.getColumnIndex(Phone.LABEL)
            val accountIdx = c.getColumnIndex(RawContacts.ACCOUNT_TYPE)
            hasAccountColumn = accountIdx >= 0
            while (c.moveToNext()) {
                if (c.position % CANCEL_CHECK_INTERVAL == 0) scopeContext.ensureActive()
                val number = c.stringAt(numberIdx)
                if (number.isNullOrBlank()) continue
                rows += Row(
                    dataId = c.getLong(idIdx),
                    rawContactId = c.longAt(rawIdx),
                    contactId = c.longAt(contactIdx),
                    lookupKey = c.stringAt(lookupIdx)?.takeIf { it.isNotBlank() },
                    displayName = c.stringAt(nameIdx),
                    number = number,
                    type = if (typeIdx >= 0 && !c.isNull(typeIdx)) c.getInt(typeIdx) else Phone.TYPE_OTHER,
                    label = c.stringAt(labelIdx),
                    accountType = c.stringAt(accountIdx).orEmpty(),
                )
            }
        }
        if (!hasAccountColumn) {
            val accounts = queryRawContactAccountTypes()
            rows.forEach { it.accountType = accounts[it.rawContactId].orEmpty() }
        }
        return Snapshot(rows, authenticatorLabels())
    }

    private fun queryPhones(): Cursor? = try {
        resolver.query(Phone.CONTENT_URI, PROJECTION_WITH_ACCOUNT, null, null, SORT_ORDER)
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "Account type not available on the phone view, using raw contacts", e)
        resolver.query(Phone.CONTENT_URI, PROJECTION, null, null, SORT_ORDER)
    }

    private fun queryRawContactAccountTypes(
        selection: String? = null,
        selectionArgs: Array<String>? = null,
    ): Map<Long, String> {
        val map = HashMap<Long, String>()
        resolver.query(
            RawContacts.CONTENT_URI,
            arrayOf(RawContacts._ID, RawContacts.ACCOUNT_TYPE),
            selection,
            selectionArgs,
            null,
        )?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(RawContacts._ID)
            val accountIdx = c.getColumnIndex(RawContacts.ACCOUNT_TYPE)
            while (c.moveToNext()) {
                map[c.getLong(idIdx)] = c.stringAt(accountIdx).orEmpty()
            }
        }
        return map
    }

    /** Labels the account apps themselves provide; may be empty if the packages are not visible. */
    private fun authenticatorLabels(): Map<String, String> {
        val authenticators = try {
            AccountManager.get(appContext).authenticatorTypes
        } catch (e: Exception) {
            return emptyMap()
        }
        val packageManager = appContext.packageManager
        val labels = HashMap<String, String>()
        for (description in authenticators) {
            if (description.labelId == 0) continue
            val label = try {
                packageManager.getText(description.packageName, description.labelId, null)
            } catch (e: Exception) {
                null
            }
            if (!label.isNullOrBlank()) labels[description.type] = label.toString()
        }
        return labels
    }

    private suspend fun buildResult(
        snapshot: Snapshot,
        config: FormatConfig,
        countryOverrides: Map<Long, String>,
    ): LoadResult.Success {
        val scopeContext = currentCoroutineContext()
        val resources = appContext.resources
        val unknownName = appContext.getString(R.string.unknown_contact_name)
        val labels = HashMap<String, String>()
        val labelFor = { type: String ->
            labels.getOrPut(type) { accountLabel(type, snapshot.authenticatorLabels) }
        }
        val counts = LinkedHashMap<String, Int>()
        val entries = ArrayList<PhoneEntry>(snapshot.rows.size)
        val globalCountry = config.countryIso.uppercase(Locale.ROOT)

        snapshot.rows.forEachIndexed { index, row ->
            if (index % CANCEL_CHECK_INTERVAL == 0) scopeContext.ensureActive()
            counts[row.accountType] = (counts[row.accountType] ?: 0) + 1
            if (row.accountType in config.excludedAccountTypes) return@forEachIndexed
            val overrideIso = countryOverrides[row.dataId]
                ?.trim()
                ?.uppercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() && it != globalCountry }
            val effectiveConfig = if (overrideIso != null) config.copy(countryIso = overrideIso) else config
            val result = formatter.format(row.number, effectiveConfig)
            entries += PhoneEntry(
                dataId = row.dataId,
                rawContactId = row.rawContactId,
                contactId = row.contactId,
                displayName = row.displayName?.takeIf { it.isNotBlank() } ?: unknownName,
                originalNumber = row.number,
                formattedNumber = result.formattedNumber,
                typeLabel = Phone.getTypeLabel(resources, row.type, row.label).toString(),
                accountType = row.accountType,
                accountLabel = labelFor(row.accountType),
                isValid = result.isValid,
                isModified = result.isModified,
                lookupKey = row.lookupKey,
                assumedCountryIso = result.assumedCountryIso,
                countryOverrideIso = overrideIso,
            )
        }

        val collator = Collator.getInstance()
        val accounts = counts
            .map { (type, count) -> AccountInfo(type, labelFor(type), count) }
            .sortedWith { a, b -> collator.compare(a.label, b.label) }
        return LoadResult.Success(markDuplicates(entries), accounts)
    }

    private fun accountLabel(type: String, authenticatorLabels: Map<String, String>): String =
        when {
            type.isEmpty() || type in DEVICE_ACCOUNT_TYPES ->
                appContext.getString(R.string.account_device)

            type in SIM_ACCOUNT_TYPES -> appContext.getString(R.string.account_sim)
            else -> authenticatorLabels[type]
                ?: KNOWN_ACCOUNT_LABELS[type]
                ?: labelFromAccountType(type)
        }

    private class RawAccount(val type: String, val name: String?, val sourceId: String?)

    /**
     * The phone view for the rows, the raw contacts for their account and server id, like the
     * account type fallback of [readSnapshot]: account name and source id are not on every
     * provider's phone view.
     */
    private suspend fun queryPhoneRows(): List<PhoneRow> {
        val scopeContext = currentCoroutineContext()
        val accounts = HashMap<Long, RawAccount>()
        resolver.query(
            RawContacts.CONTENT_URI,
            arrayOf(RawContacts._ID, RawContacts.ACCOUNT_TYPE, RawContacts.ACCOUNT_NAME, RawContacts.SOURCE_ID),
            null,
            null,
            null,
        )?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(RawContacts._ID)
            val typeIdx = c.getColumnIndex(RawContacts.ACCOUNT_TYPE)
            val nameIdx = c.getColumnIndex(RawContacts.ACCOUNT_NAME)
            val sourceIdx = c.getColumnIndex(RawContacts.SOURCE_ID)
            while (c.moveToNext()) {
                accounts[c.getLong(idIdx)] = RawAccount(
                    type = c.stringAt(typeIdx).orEmpty(),
                    name = c.stringAt(nameIdx),
                    sourceId = c.stringAt(sourceIdx)?.takeIf { it.isNotBlank() },
                )
            }
        }
        val cursor = resolver.query(Phone.CONTENT_URI, PHONE_ROW_PROJECTION, null, null, "${Phone._ID} ASC")
            ?: throw IllegalStateException("Contacts provider unavailable")
        val rows = ArrayList<PhoneRow>(cursor.count.coerceAtLeast(0))
        cursor.use { c ->
            val idIdx = c.getColumnIndexOrThrow(Phone._ID)
            val rawIdx = c.getColumnIndex(Phone.RAW_CONTACT_ID)
            val lookupIdx = c.getColumnIndex(Phone.LOOKUP_KEY)
            val nameIdx = c.getColumnIndex(Phone.DISPLAY_NAME_PRIMARY)
            val numberIdx = c.getColumnIndexOrThrow(Phone.NUMBER)
            while (c.moveToNext()) {
                if (c.position % CANCEL_CHECK_INTERVAL == 0) scopeContext.ensureActive()
                val number = c.stringAt(numberIdx)
                if (number.isNullOrBlank()) continue
                val rawContactId = c.longAt(rawIdx)
                val account = accounts[rawContactId]
                rows += PhoneRow(
                    dataId = c.getLong(idIdx),
                    rawContactId = rawContactId,
                    lookupKey = c.stringAt(lookupIdx)?.takeIf { it.isNotBlank() },
                    accountType = account?.type.orEmpty(),
                    accountName = account?.name,
                    sourceId = account?.sourceId,
                    displayName = c.stringAt(nameIdx),
                    number = number,
                )
            }
        }
        return rows
    }

    // endregion

    // region Call options

    /** The phone, known call and chat rows of [contactId], from every account, oldest first. */
    private fun queryCallData(contactId: Long): List<ContactDataRow> {
        val args = arrayOf(contactId.toString(), Phone.CONTENT_ITEM_TYPE) +
            CallMimeTypes.KNOWN.keys + CallMimeTypes.CHATS.keys + CallMimeTypes.THREEMA_LIKE
        val query = { projection: Array<String> ->
            resolver.query(Data.CONTENT_URI, projection, CALL_DATA_SELECTION, args, Data._ID)
        }
        val cursor = try {
            query(CALL_DATA_PROJECTION_WITH_ACCOUNT)
        } catch (e: IllegalArgumentException) {
            query(CALL_DATA_PROJECTION)
        } ?: return emptyList()
        val rows = ArrayList<ContactDataRow>()
        var hasAccountColumn = true
        cursor.use { c ->
            val idIdx = c.getColumnIndexOrThrow(Data._ID)
            val rawIdx = c.getColumnIndex(Data.RAW_CONTACT_ID)
            val mimeIdx = c.getColumnIndexOrThrow(Data.MIMETYPE)
            val accountIdx = c.getColumnIndex(RawContacts.ACCOUNT_TYPE)
            val data1Idx = c.getColumnIndex(Data.DATA1)
            val data3Idx = c.getColumnIndex(Data.DATA3)
            hasAccountColumn = accountIdx >= 0
            while (c.moveToNext()) {
                rows += ContactDataRow(
                    dataId = c.getLong(idIdx),
                    rawContactId = c.longAt(rawIdx),
                    mimeType = c.stringAt(mimeIdx) ?: continue,
                    accountType = c.stringAt(accountIdx).orEmpty(),
                    data1 = c.stringAt(data1Idx),
                    data3 = c.stringAt(data3Idx),
                )
            }
        }
        if (hasAccountColumn) return rows
        val accounts = queryRawContactAccountTypes("${RawContacts.CONTACT_ID} = ?", arrayOf(contactId.toString()))
        return rows.map { row ->
            val account = accounts[row.rawContactId].orEmpty()
            ContactDataRow(row.dataId, row.rawContactId, row.mimeType, account, row.data1, row.data3)
        }
    }

    /**
     * Keeps the calls an activity can start for TidyDial: exactly one handler (in the app that
     * owns the row's account, when known), exported and not guarded by a permission TidyDial
     * lacks. Most messaging apps guard their call activity with CALL_PHONE; those calls are kept,
     * since TidyDial asks for it when one is picked, together with the app's chat to open instead.
     */
    private fun resolveCalls(calls: List<CallRow>): List<CallOption.App> {
        if (calls.isEmpty()) return emptyList()
        val packageManager = appContext.packageManager
        val packages = authenticatorPackages()
        val labels by lazy { authenticatorLabels() }
        val collator = Collator.getInstance()
        return calls
            .mapNotNull { call ->
                val row = call.row
                val activity = packageManager.handler(row, packages[row.accountType])
                    ?.takeIf { canStart(it) }
                    ?: return@mapNotNull null
                // loadLabel falls back to the package name, which is no name to show.
                val label = activity.applicationInfo?.loadLabel(packageManager)?.toString()
                    ?.takeIf { it.isNotBlank() && it != activity.packageName }
                    ?: accountLabel(row.accountType, labels)
                val needsCallPermission = activity.permission == Manifest.permission.CALL_PHONE
                // The chat must open in the same app, and without the call permission.
                val chat = call.chat.takeIf { needsCallPermission }?.let { chat ->
                    packageManager.handler(chat, activity.packageName)
                        ?.takeIf { canStart(it) && it.permission != Manifest.permission.CALL_PHONE }
                        ?.let { AppChat(it.packageName, it.name, chat.dataId, chat.mimeType) }
                }
                CallOption.App(
                    label = label,
                    isVideo = call.isVideo,
                    packageName = activity.packageName,
                    activityName = activity.name,
                    dataId = row.dataId,
                    mimeType = row.mimeType,
                    needsCallPermission = needsCallPermission,
                    chat = chat,
                )
            }
            .distinctBy { it.packageName to it.isVideo }
            .sortedWith(compareBy<CallOption.App, String>(collator) { it.label }.thenBy { it.isVideo })
    }

    /**
     * The activity that opens [row]. Apps that open any type (a text editor with a wildcard type)
     * match too, so only activities that name the row's exact mimetype count. The search is limited
     * to [packageName] when the owning app is known; otherwise a package named like the row's
     * account type wins over other apps naming the same type.
     */
    private fun PackageManager.handler(row: ContactDataRow, packageName: String?): ActivityInfo? {
        val intent = appCallIntent(row.dataId, row.mimeType)
        packageName?.let(intent::setPackage)
        val candidates = defaultActivities(intent, PackageManager.GET_RESOLVED_FILTER)
            .filter { it.filter?.namesType(row.mimeType) != false }
            .mapNotNull { it.activityInfo }
        return candidates.singleOrNull { it.packageName == row.accountType } ?: candidates.singleOrNull()
    }

    /** The filter lists [mimeType] itself, not a wildcard type that also covers it. */
    private fun IntentFilter.namesType(mimeType: String): Boolean =
        (0 until countDataTypes()).any { getDataType(it) == mimeType }

    /** Exported, and guarded by no permission TidyDial lacks but CALL_PHONE, asked for on use. */
    private fun canStart(activity: ActivityInfo): Boolean {
        val permission = activity.permission
        return activity.exported &&
            (permission == null || permission == Manifest.permission.CALL_PHONE || hasPermission(permission))
    }

    /** Account type to the package of the app that owns it; may be empty if none is visible. */
    private fun authenticatorPackages(): Map<String, String> = try {
        AccountManager.get(appContext).authenticatorTypes.associate { it.type to it.packageName }
    } catch (e: Exception) {
        emptyMap()
    }

    private fun PackageManager.canDial(phone: CallOption.Phone): Boolean =
        defaultActivities(phone.toIntent()).isNotEmpty()

    private fun PackageManager.defaultActivities(intent: Intent, extraFlags: Int = 0): List<ResolveInfo> {
        val flags = PackageManager.MATCH_DEFAULT_ONLY or extraFlags
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            queryIntentActivities(intent, flags)
        }
    }

    // endregion

    // region Writing

    private enum class Outcome { UPDATED, SKIPPED, FAILED }

    /** [revokedAt]: index of the row that hit a SecurityException; later rows were not attempted. */
    private class BatchOutcome(val outcomes: List<Outcome>, val revokedAt: Int = -1) {
        val permissionRevoked: Boolean get() = revokedAt >= 0
    }

    /**
     * Applies `before -> after` changes. Runs to completion even if the caller is cancelled, so the
     * returned journal always describes what was written.
     */
    private suspend fun execute(
        changes: List<JournalEntry>,
        onProgress: ProgressCallback,
    ): UpdateResult = withContext(NonCancellable + ioDispatcher) {
        val total = changes.size
        if (total == 0) return@withContext UpdateResult(0, 0, 0, emptyList())
        if (!hasPermission(Manifest.permission.WRITE_CONTACTS)) {
            return@withContext UpdateResult(0, 0, total, emptyList(), permissionRevoked = true)
        }

        var updated = 0
        var skipped = 0
        var failed = 0
        var done = 0
        val journal = ArrayList<JournalEntry>(total)
        val skippedIds = HashSet<Long>()
        val failedIds = HashSet<Long>()
        onProgress(0, total)

        for (batch in changes.chunked(BATCH_SIZE)) {
            val result = applyBatch(batch)
            batch.forEachIndexed { index, change ->
                when (result.outcomes[index]) {
                    Outcome.UPDATED -> {
                        updated++
                        journal += change
                    }

                    Outcome.SKIPPED -> {
                        skipped++
                        skippedIds += change.dataId
                    }

                    Outcome.FAILED -> {
                        failed++
                        val attempted = !result.permissionRevoked || index < result.revokedAt
                        if (attempted) failedIds += change.dataId
                    }
                }
            }
            done += batch.size
            if (result.permissionRevoked) {
                failed += total - done
                return@withContext UpdateResult(
                    updated, skipped, failed, journal,
                    permissionRevoked = true,
                    skippedIds = skippedIds,
                    failedIds = failedIds,
                )
            }
            onProgress(done, total)
        }
        UpdateResult(updated, skipped, failed, journal, skippedIds = skippedIds, failedIds = failedIds)
    }

    private fun applyBatch(batch: List<JournalEntry>): BatchOutcome {
        val operations = batch.mapTo(ArrayList<ContentProviderOperation>(batch.size)) { it.toOperation() }
        try {
            val results = resolver.applyBatch(ContactsContract.AUTHORITY, operations)
            val outcomes = batch.indices.map { index ->
                if ((results.getOrNull(index)?.count ?: 0) > 0) Outcome.UPDATED else Outcome.SKIPPED
            }
            return BatchOutcome(outcomes)
        } catch (e: Exception) {
            Log.w(TAG, "Batch update failed, retrying one by one", e)
        }

        val outcomes = ArrayList<Outcome>(batch.size)
        var revokedAt = -1
        for ((index, change) in batch.withIndex()) {
            if (revokedAt >= 0) {
                outcomes += Outcome.FAILED
                continue
            }
            outcomes += try {
                applySingle(change)
            } catch (e: SecurityException) {
                revokedAt = index
                Outcome.FAILED
            } catch (e: Exception) {
                Log.w(TAG, "Update of data row ${change.dataId} failed", e)
                Outcome.FAILED
            }
        }
        return BatchOutcome(outcomes, revokedAt)
    }

    private fun applySingle(change: JournalEntry): Outcome {
        val results = resolver.applyBatch(ContactsContract.AUTHORITY, arrayListOf(change.toOperation()))
        if ((results.firstOrNull()?.count ?: 0) > 0) return Outcome.UPDATED
        // A failed batch can commit rows before a yield point; those already hold the new value.
        return if (currentNumber(change.dataId) == change.after) Outcome.UPDATED else Outcome.SKIPPED
    }

    private fun currentNumber(dataId: Long): String? =
        resolver.query(
            Data.CONTENT_URI,
            arrayOf(Phone.NUMBER),
            "${Data._ID} = ? AND ${Data.MIMETYPE} = ?",
            arrayOf(dataId.toString(), Phone.CONTENT_ITEM_TYPE),
            null,
        )?.use { if (it.moveToFirst()) it.getString(0) else null }

    /** Optimistic update: only matches while the row still holds the number we expect. */
    private fun JournalEntry.toOperation(): ContentProviderOperation =
        ContentProviderOperation.newUpdate(Data.CONTENT_URI)
            .withSelection(
                OPTIMISTIC_SELECTION,
                arrayOf(dataId.toString(), Phone.CONTENT_ITEM_TYPE, before),
            )
            .withValue(Phone.NUMBER, after)
            .withYieldAllowed(true)
            .build()

    // endregion

    private companion object {
        const val TAG = "ContactsRepository"
        const val BATCH_SIZE = 50
        const val CANCEL_CHECK_INTERVAL = 256

        val PROJECTION = arrayOf(
            Phone._ID,
            Phone.RAW_CONTACT_ID,
            Phone.CONTACT_ID,
            Phone.LOOKUP_KEY,
            Phone.DISPLAY_NAME_PRIMARY,
            Phone.NUMBER,
            Phone.TYPE,
            Phone.LABEL,
        )
        val PROJECTION_WITH_ACCOUNT = PROJECTION + RawContacts.ACCOUNT_TYPE

        val PHONE_ROW_PROJECTION = arrayOf(
            Phone._ID,
            Phone.RAW_CONTACT_ID,
            Phone.LOOKUP_KEY,
            Phone.DISPLAY_NAME_PRIMARY,
            Phone.NUMBER,
        )

        val SORT_ORDER =
            "${Phone.DISPLAY_NAME_PRIMARY} COLLATE LOCALIZED ASC, ${Phone.CONTACT_ID} ASC, ${Phone._ID} ASC"

        val CALL_DATA_PROJECTION = arrayOf(
            Data._ID,
            Data.RAW_CONTACT_ID,
            Data.MIMETYPE,
            Data.DATA1,
            Data.DATA3,
        )
        val CALL_DATA_PROJECTION_WITH_ACCOUNT = CALL_DATA_PROJECTION + RawContacts.ACCOUNT_TYPE

        val CALL_DATA_SELECTION = "${Data.CONTACT_ID} = ? AND (${Data.MIMETYPE} IN (" +
            List(CallMimeTypes.KNOWN.size + CallMimeTypes.CHATS.size + 1) { "?" }.joinToString() +
            ") OR ${Data.MIMETYPE} LIKE ?)"

        val OPTIMISTIC_SELECTION =
            "${Data._ID} = ? AND ${Data.MIMETYPE} = ? AND ${Phone.NUMBER} = ?"

        /** Local "phone" accounts used by various OEMs instead of a null account. */
        val DEVICE_ACCOUNT_TYPES = setOf(
            "vnd.sec.contact.phone",
            "com.android.localphone",
            "com.android.huawei.phone",
            "com.oppo.contacts.device",
            "com.sonyericsson.localcontacts",
            "com.htc.android.pcsc",
            "com.motorola.contacts.preloaded",
        )

        val SIM_ACCOUNT_TYPES = setOf(
            "vnd.sec.contact.sim",
            "vnd.sec.contact.sim2",
            "com.android.sim",
            "com.android.contacts.sim",
        )

        /** Brand names (not translated) for accounts whose package label may not be visible. */
        val KNOWN_ACCOUNT_LABELS = mapOf(
            "com.google" to "Google",
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "org.telegram.messenger" to "Telegram",
            "org.thoughtcrime.securesms" to "Signal",
            "com.viber.voip" to "Viber",
            "ch.threema.app" to "Threema",
            "com.skype.contacts.sync" to "Skype",
            "com.skype.raider" to "Skype",
            "com.facebook.auth.login" to "Facebook",
            "com.facebook.messenger" to "Messenger",
            "com.google.android.apps.tachyon" to "Google Meet",
            "com.microsoft.office.outlook.USER_ACCOUNT" to "Outlook",
            "com.android.exchange" to "Exchange",
            "com.google.android.gm.exchange" to "Exchange",
            "eu.faircode.email" to "FairEmail",
            "at.bitfire.davdroid" to "DAVx⁵",
            "at.bitfire.davdroid.address_book" to "DAVx⁵",
        )

        private val GENERIC_SEGMENTS = setOf(
            "com", "org", "net", "io", "de", "ch", "eu", "at", "android", "apps", "app",
            "contacts", "contact", "sync", "account", "accounts", "type",
        )

        fun labelFromAccountType(type: String): String {
            val segment = type.split('.')
                .firstOrNull { it.isNotBlank() && it.lowercase(Locale.ROOT) !in GENERIC_SEGMENTS }
                ?: type.substringAfterLast('.').ifBlank { type }
            return segment.replaceFirstChar { it.titlecase(Locale.getDefault()) }
        }
    }
}

/**
 * Flags modified entries whose formatted number will collide with another valid phone row
 * on the same raw contact (same account) that currently holds a different string.
 */
internal fun markDuplicates(entries: List<PhoneEntry>): List<PhoneEntry> {
    val duplicateIds = HashSet<Long>()
    entries.asSequence()
        .filter { it.isValid }
        .groupBy { it.rawContactId to it.formattedNumber.trim() }
        .values
        .forEach { bucket ->
            if (bucket.size > 1 &&
                bucket.any { it.isModified } &&
                bucket.map { it.originalNumber.trim() }.distinct().size > 1
            ) {
                bucket.forEach { if (it.isModified) duplicateIds += it.dataId }
            }
        }
    if (duplicateIds.isEmpty()) return entries
    return entries.map { entry ->
        if (entry.dataId in duplicateIds) entry.copy(willDuplicate = true) else entry
    }
}

private fun Cursor.stringAt(index: Int): String? =
    if (index < 0 || isNull(index)) null else getString(index)

private fun Cursor.longAt(index: Int, default: Long = -1L): Long =
    if (index < 0 || isNull(index)) default else getLong(index)
