package com.fuji.foundation.permission.checklist

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecklistPolicyTest {
    @Test fun unknownCanOfferContinueButStillNeedsDecision() {
        val items = listOf(true to ChecklistState.GRANTED, true to ChecklistState.UNKNOWN)
        assertTrue(ChecklistPolicy.canOfferContinue(items))
        assertFalse(ChecklistPolicy.canContinue(items))
    }

    @Test fun explicitDeferralAllowsEntryButNeverOverridesDenied() {
        assertTrue(ChecklistPolicy.canContinue(listOf(true to ChecklistState.DEFERRED)))
        val items = listOf(true to ChecklistState.DEFERRED, true to ChecklistState.DENIED)
        assertFalse(ChecklistPolicy.canOfferContinue(items))
        assertFalse(ChecklistPolicy.canContinue(items))
    }

    @Test fun optionalDeniedDoesNotBlockContinuePrompt() {
        assertTrue(ChecklistPolicy.canOfferContinue(listOf(
            true to ChecklistState.UNKNOWN, false to ChecklistState.DENIED,
        )))
    }

    @Test fun oneDeniedRequiredItemBlocksOtherwiseCompleteList() {
        val items = MutableList(100) { true to ChecklistState.GRANTED }
        items[99] = true to ChecklistState.DENIED
        assertFalse(ChecklistPolicy.canContinue(items))
    }

    @Test fun unknownCannotPassWithoutExplicitConfirmation() {
        assertFalse(ChecklistPolicy.canContinue(listOf(true to ChecklistState.UNKNOWN)))
        assertTrue(ChecklistPolicy.canContinue(listOf(true to ChecklistState.CONFIRMED)))
    }

    @Test fun revokedPermissionBlocksEvenAfterPreviousSuccess() {
        assertTrue(ChecklistPolicy.canContinue(listOf(true to ChecklistState.GRANTED)))
        assertFalse(ChecklistPolicy.canContinue(listOf(true to ChecklistState.DENIED)))
    }

    @Test fun optionalItemsDoNotBlockRequiredItems() {
        assertTrue(ChecklistPolicy.canContinue(listOf(
            true to ChecklistState.GRANTED, false to ChecklistState.DENIED, false to ChecklistState.UNKNOWN,
        )))
        assertFalse(ChecklistPolicy.canContinue(listOf(
            true to ChecklistState.UNKNOWN, false to ChecklistState.GRANTED,
        )))
    }

    @Test fun olderPlatformNotApplicableItemsDoNotBlock() {
        assertTrue(ChecklistPolicy.canContinue(listOf(true to ChecklistState.NOT_APPLICABLE)))
    }
}
