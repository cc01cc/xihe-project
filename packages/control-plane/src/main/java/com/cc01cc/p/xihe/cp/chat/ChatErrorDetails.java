package com.cc01cc.p.xihe.cp.chat;

final class ChatErrorDetails {
    private ChatErrorDetails() {
    }
    static String safeErrorDetail(String code) {
        if (code == null) {
            return null;
        }
        return switch (code) {
            case "CONTEXT_OVERFLOW" -> "上下文超限，已压缩并重试一次，仍超出限制";
            case "LLM_OUTPUT_TRUNCATED" -> "模型输出被长度截断，本轮回答可能不完整，可让模型继续";
            case "RUN_BUDGET_EXHAUSTED" -> "本次运行已达到累计预算上限";
            case "RUN_NO_PROGRESS" -> "检测到重复或无进展动作，运行已停止";
            default -> null;
        };
    }
}
