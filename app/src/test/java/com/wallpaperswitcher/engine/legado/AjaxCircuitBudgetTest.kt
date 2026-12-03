package com.wallpaperswitcher.engine.legado

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `java.ajax` 的单次求值请求预算（v1.2 起 500）。
 *
 * 域名熔断只认传输层失败、同址限流只认同一个 URL，一条拼不同 URL 的
 * `for(i=0;;i++)` 规则能绕过两者；这里保证预算到了就停。
 */
class AjaxCircuitBudgetTest {

    @Test
    fun `one evaluation may issue exactly the budget`() {
        AjaxCircuit.beginEvaluation()
        repeat(AjaxCircuit.MAX_REQUESTS_PER_EVALUATION) {
            assertFalse(AjaxCircuit.requestBudgetExhausted())
        }
        assertTrue(AjaxCircuit.requestBudgetExhausted())
    }

    @Test
    fun `beginning an evaluation resets the budget`() {
        AjaxCircuit.beginEvaluation()
        repeat(AjaxCircuit.MAX_REQUESTS_PER_EVALUATION + 7) { AjaxCircuit.requestBudgetExhausted() }
        AjaxCircuit.beginEvaluation()
        assertFalse(AjaxCircuit.requestBudgetExhausted())
    }
}
