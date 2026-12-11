package com.galiais.agent

import com.galiais.agent.engine.ExtensionRepository
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditBatch2M4Test {
    @Test fun rollbackRequiresExplicitBooleanSuccess() {
        ExtensionRepository.requireRollbackSuccess(JSONObject().put("ok", true))
        for (value in listOf(false, "true", JSONObject.NULL)) {
            val result = JSONObject().put("ok", value).put("error", "激活失败").put("rolledBack", true)
            val failure = runCatching { ExtensionRepository.requireRollbackSuccess(result) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("激活失败；原版本已恢复"))
        }
        assertTrue(runCatching { ExtensionRepository.requireRollbackSuccess(JSONObject()) }.isFailure)
    }

    @Test fun failedRecoveryReportsBothErrors() {
        val result = JSONObject().put("ok", false).put("error", "目标激活失败")
            .put("rolledBack", false).put("rollbackError", "恢复目录失败")
        val failure = runCatching { ExtensionRepository.requireRollbackSuccess(result) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("目标激活失败；原版本恢复未确认：恢复目录失败"))
    }
}
