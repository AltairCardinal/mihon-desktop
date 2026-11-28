package eu.kanade.tachiyomi.network

import okhttp3.OkHttp
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Runs the exact shared contract with Android's real OkHttp asset-backed PSL and initialized application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidSourceSessionMergeTest {
    private val contract = SourceSessionMergeContract()

    @Before
    fun initializeAndroidOkHttp() = OkHttp.initialize(RuntimeEnvironment.getApplication())

    @Test fun `same name different paths merge browser edit and concurrent HTTP edit independently`() =
        contract.`same name different paths merge browser edit and concurrent HTTP edit independently`()

    @Test fun `same key divergent value or attributes conflicts while identical concurrent edits converge`() =
        contract.`same key divergent value or attributes conflicts while identical concurrent edits converge`()

    @Test fun `empty partial read is unknown while complete domains delete only exact enumerated domain`() =
        contract.`empty partial read is unknown while complete domains delete only exact enumerated domain`()

    @Test fun `explicit deletion works for partial read and protects a concurrent replacement`() =
        contract.`explicit deletion works for partial read and protects a concurrent replacement`()

    @Test fun `expiry is distinct from logout and session cookies keep null lifetime`() =
        contract.`expiry is distinct from logout and session cookies keep null lifetime`()

    @Test fun `scope epoch and baseline revision mismatches reject old browser attempt`() =
        contract.`scope epoch and baseline revision mismatches reject old browser attempt`()

    @Test fun `canonical domain normalization preserves parent domain and host only rules`() =
        contract.`canonical domain normalization preserves parent domain and host only rules`()

    @Test fun `unsupported partition or unknown imported attributes reject the whole change`() =
        contract.`unsupported partition or unknown imported attributes reject the whole change`()

    @Test fun `learning unknown same site alone cannot overwrite concurrent HTTP change`() =
        contract.`learning unknown same site alone cannot overwrite concurrent HTTP change`()

    @Test fun `invalid attributes duplicates and bounded input reject without partial output`() =
        contract.`invalid attributes duplicates and bounded input reject without partial output`()

    @Test fun `direct CAS validation refuses newly unknown attributes without rejecting unchanged legacy state`() =
        contract.`direct CAS validation refuses newly unknown attributes without rejecting unchanged legacy state`()

    @Test fun `public suffix exact host cannot authorize a domain cookie for its descendants`() =
        contract.`public suffix exact host cannot authorize a domain cookie for its descendants`()

    @Test fun `host only is a preserved attribute and partition keys remain distinct when supported`() =
        contract.`host only is a preserved attribute and partition keys remain distinct when supported`()

    @Test fun `attribute capability secure prefixes and aggregate budgets are explicit`() =
        contract.`attribute capability secure prefixes and aggregate budgets are explicit`()

    @Test fun `semicolon value cannot create an additional outgoing Cookie pair`() =
        contract.`semicolon value cannot create an additional outgoing Cookie pair`()

    @Test fun `expiry outside the production Cookie range cannot be silently clamped on import`() =
        contract.`expiry outside the production Cookie range cannot be silently clamped on import`()

    @Test fun `secrets do not escape through cookies snapshots deltas or merge diagnostics`() =
        contract.`secrets do not escape through cookies snapshots deltas or merge diagnostics`()
}
