package tachiyomi.domain.source.service

import org.junit.jupiter.api.Test

class AndroidPreparedBrowserCommitTest {
    private val contract = PreparedBrowserCommitContract()

    @Test fun defaultConsumerRejectsPrepared() = contract.defaultConsumerCannotBypassItsGuardedCommitter()

    @Test fun browserRejectionKeepsItsSafeFailureReason() = contract.browserRejectionKeepsItsSafeFailureReason()

    @Test fun appliedCommitDoesNotReplaceTheSessionAgain() = contract.appliedCommitDoesNotReplaceTheSessionAgain()

    @Test fun preparedCancellationAndFailureRemainTruthful() = contract.preparedCancellationAndFailureRemainTruthful()

    @Test fun cancelledCallerCannotClaim() = contract.originalCallerCancellationIsVisibleAtDelayedClaim()
}
