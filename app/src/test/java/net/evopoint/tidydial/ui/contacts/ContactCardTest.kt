package net.evopoint.tidydial.ui.contacts

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.evopoint.tidydial.ui.ContactFilter
import net.evopoint.tidydial.ui.UiAction
import net.evopoint.tidydial.ui.UiState
import net.evopoint.tidydial.ui.preview.SampleData
import net.evopoint.tidydial.ui.theme.TidyDialTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class ContactCardTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val actions = mutableListOf<UiAction>()
    private val openedContacts = mutableListOf<Long>()
    private val countryPickerItems = mutableListOf<List<Long>>()

    private fun setList(state: UiState) {
        composeRule.setContent {
            TidyDialTheme(dynamicColor = false) {
                ContactList(
                    state = state,
                    onAction = { actions += it },
                    contentPadding = PaddingValues(),
                    bottomClearance = 16.dp,
                    onOpenContact = { openedContacts += it.contactId },
                    onPickCountry = { countryPickerItems += it.dataIds },
                )
            }
        }
    }

    @Test
    fun avatarTogglesOnlyTheShownNumbers() {
        // Avery's work number (102) is unticked, so the Selected filter shows 101 and 103.
        val selection = SampleData.defaultSelection - 102L
        setList(SampleData.uiState(filter = ContactFilter.SELECTED, selection = selection))

        composeRule.onNodeWithContentDescription("Clear numbers of Avery Sample").performClick()

        assertEquals(listOf(UiAction.ToggleContact(1L, listOf(101L, 103L))), actions)
    }

    @Test
    fun sameNumberInTwoAccountsIsOneRowThatTogglesBoth() {
        val entries = SampleData.mostlyTidyEntries
        val state = SampleData.uiState(entries = entries, selection = setOf(1301L, 1302L))
        setList(state)

        // One row (and one checkbox) for the number stored in Google and Google Meet.
        composeRule.onAllNodesWithText("Casey Demo").assertCountEquals(1)
        val row = composeRule.onNodeWithContentDescription(
            "Mobile, Google and Google Meet, 4155550133 will become +1 415-555-0133, Assumes US",
        )
        row.assertIsOn()
        row.performClick()
        assertEquals(listOf(UiAction.ToggleEntries(listOf(1301L, 1302L))), actions)
    }

    @Test
    fun partlySelectedDuplicateShowsUnchecked() {
        setList(SampleData.uiState(entries = SampleData.mostlyTidyEntries, selection = setOf(1301L)))
        composeRule.onNodeWithContentDescription(
            "Mobile, Google and Google Meet, 4155550133 will become +1 415-555-0133, Assumes US",
        ).assertIsOff()
    }

    @Test
    fun cardStatusCountsMergedNumbersOnce() {
        setList(SampleData.uiState(entries = SampleData.mostlyTidyEntries, selection = setOf(1301L, 1302L)))
        // Casey's number is in two accounts but counts once; Frankie's is not selected.
        composeRule.onAllNodesWithText("1 of 1 selected").assertCountEquals(1)
        composeRule.onAllNodesWithText("0 of 1 selected").assertCountEquals(1)
    }

    @Test
    fun upToDateNumbersKeepTheirTalkBackDescription() {
        setList(SampleData.uiState(entries = SampleData.tidyEntries, selection = emptySet()))
        composeRule.onNodeWithContentDescription("Mobile, Google, +1 646-555-0144, already formatted")
            .assertDoesNotExist()
        composeRule.onNodeWithContentDescription(
            "Mobile, Google and WhatsApp, +1 646-555-0144, already formatted",
        ).assertExists()
        composeRule.onNodeWithContentDescription("Work, Google, +1 310-555-0145, already formatted")
            .assertExists()
    }

    @Test
    fun callButtonIsItsOwnControlAndDoesNotToggle() {
        setList(SampleData.uiState(entries = SampleData.mostlyTidyEntries, selection = setOf(1301L, 1302L)))

        val call = composeRule.onNodeWithContentDescription("Call +1 415-555-0133")
        call.assertHasClickAction()
        call.performClick()

        // One call for the merged number; the row's checkbox state is untouched.
        assertEquals(listOf(UiAction.Call(listOf(1301L, 1302L))), actions)
        composeRule.onNodeWithContentDescription(
            "Mobile, Google and Google Meet, 4155550133 will become +1 415-555-0133, Assumes US",
        ).assertIsOn()
    }

    @Test
    fun everyKindOfRowHasACallButton() {
        setList(SampleData.uiState(filter = ContactFilter.ALL))
        // Tidy, changing (named by the formatted number) and invalid (as stored).
        composeRule.onNodeWithContentDescription("Call +1 415-555-0132").assertHasClickAction()
        composeRule.onNodeWithContentDescription("Call +1 212-555-0101").assertHasClickAction()
        composeRule.onNodeWithContentDescription("Call 555-01").performClick()
        assertEquals(listOf(UiAction.Call(listOf(401L))), actions)
    }

    @Test
    fun callButtonIsAMinimumTouchTarget() {
        setList(SampleData.uiState(entries = SampleData.tidyEntries, selection = emptySet()))
        // The 40dp button reserves room for a 48dp touch target around it.
        val bounds = composeRule.onNodeWithContentDescription("Call +1 646-555-0144")
            .fetchSemanticsNode().touchBoundsInRoot
        val min = with(composeRule.density) { 48.dp.toPx() }
        assertTrue("touch target ${bounds.size}", bounds.width >= min - 1 && bounds.height >= min - 1)
    }

    @Test
    fun openContactButtonReportsContact() {
        setList(SampleData.uiState(filter = ContactFilter.INVALID))
        composeRule.onNodeWithContentDescription("Open Dana Testperson in Contacts").performClick()
        assertEquals(listOf(4L), openedContacts)
    }

    @Test
    fun countryButtonAppearsOnInvalidAndAssumedRowsButNotExplicitForeign() {
        setList(SampleData.uiState(filter = ContactFilter.ALL))
        // Invalid number offers country picker.
        composeRule.onNodeWithContentDescription("Change country for 555-01").performClick()
        // Assumed US number offers country picker.
        composeRule.onNodeWithContentDescription("Change country for +1 212-555-0101").performClick()
        // Explicit +44 number does not offer country picker.
        composeRule.onNodeWithContentDescription("Change country for +44 20 7946 0958").assertDoesNotExist()
        assertEquals(listOf(listOf(401L), listOf(101L)), countryPickerItems)
    }

    @Test
    fun duplicateWarningAndCountryOverrideShowInRowAndTalkBack() {
        val entries = listOf(
            SampleData.entries.first().copy(
                dataId = 9001L,
                originalNumber = "02079460123",
                formattedNumber = "+44 20 7946 0123",
                assumedCountryIso = "GB",
                countryOverrideIso = "GB",
                willDuplicate = true,
            ),
        )
        setList(SampleData.uiState(entries = entries, selection = setOf(9001L)))
        composeRule.onNodeWithContentDescription(
            "Mobile, Google, 02079460123 will become +44 20 7946 0123, Using GB, Matches another number on this contact",
        ).assertExists()
    }
}
