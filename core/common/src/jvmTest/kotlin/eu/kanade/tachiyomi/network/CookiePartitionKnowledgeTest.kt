package eu.kanade.tachiyomi.network

import org.junit.jupiter.api.Test

class CookiePartitionKnowledgeTest {
    private val contract = CookiePartitionKnowledgeContract()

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
