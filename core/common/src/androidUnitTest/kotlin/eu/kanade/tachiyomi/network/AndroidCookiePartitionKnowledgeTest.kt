package eu.kanade.tachiyomi.network

import okhttp3.OkHttp
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidCookiePartitionKnowledgeTest {
    private val contract = CookiePartitionKnowledgeContract()

    @Before fun initializeOkHttp() = OkHttp.initialize(RuntimeEnvironment.getApplication())

    @Test
    fun unknownPartitionCannotBecomeAnImportedUnpartitionedCookie() =
        contract.unknownPartitionCannotBecomeAnImportedUnpartitionedCookie()

    @Test
    fun learningPartitionKnowledgeCannotOverwriteConcurrentHttpChange() =
        contract.learningPartitionKnowledgeCannotOverwriteConcurrentHttpChange()

    @Test
    fun partitionKeyAndDeclaredKnowledgeMustAgreeEvenWhenPartitioningIsSupported() =
        contract.partitionKeyAndDeclaredKnowledgeMustAgreeEvenWhenPartitioningIsSupported()
}
