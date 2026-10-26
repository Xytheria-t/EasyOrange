package com.cartethyia.easyorange.ai.domain.exception;

/**
 * 模型角色熔断打开时的快速失败信号 —— 属于控制流异常，不映射 HTTP 响应（不继承 BaseBusinessException）：
 * 生成链路外层 {@code ChatAppService} 会把它和供应商超时一样收敛成 stale 旧回答 / 降级文案。
 */
public class ModelCircuitOpenException extends RuntimeException {

    public ModelCircuitOpenException(String circuit) {
        super("模型角色 " + circuit + " 已熔断，快速失败");
    }
}
