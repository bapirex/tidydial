package net.evopoint.tidydial.model

/**
 * One phone number row (`ContactsContract.Data` row with the Phone mimetype).
 *
 * @property lookupKey `ContactsContract.Contacts.LOOKUP_KEY` for opening the contact in the
 *   system Contacts app; null when unavailable.
 * @property accountType raw `RawContacts.ACCOUNT_TYPE`; empty for device-only contacts.
 * @property accountLabel human readable account name.
 * @property isModified true when [formattedNumber] differs from [originalNumber].
 * @property assumedCountryIso ISO country code assumed when adding a country code to a number
 *   that had none; null when the number already carried a country code, is unchanged or stays
 *   in national format.
 * @property countryOverrideIso per-number ISO country override chosen by the user for this session;
 *   null when using the global country setting.
 * @property willDuplicate true when applying this change will produce the same formatted number
 *   as another row on the same raw contact.
 */
data class PhoneEntry(
    val dataId: Long,
    val rawContactId: Long,
    val contactId: Long,
    val displayName: String,
    val originalNumber: String,
    val formattedNumber: String,
    val typeLabel: String,
    val accountType: String,
    val accountLabel: String,
    val isValid: Boolean,
    val isModified: Boolean,
    val lookupKey: String? = null,
    val assumedCountryIso: String? = null,
    val countryOverrideIso: String? = null,
    val willDuplicate: Boolean = false,
)
