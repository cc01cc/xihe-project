package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.egress.TestOutboundUrlPolicies;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@TestConfiguration
public class TestEgressConfiguration {
    @Bean
    @Primary
    OutboundUrlPolicy testOutboundUrlPolicy(
            @Value("${cp.egress.web-fetch-allowed-hosts:}") String webFetchAllowedHosts) {
        return TestOutboundUrlPolicies.publicResolver(
                EGRESS_TEST_ALLOWED_HOSTS, true, webFetchAllowedHosts);
    }
    private static final String EGRESS_TEST_ALLOWED_HOSTS = String.join(",",
            "provider.invalid", "127.0.0.1", "localhost",
            "api.anthropic.com", "api.baichuan-ai.com", "api.cohere.ai", "api.deepseek.com",
            "api.fireworks.ai", "api.groq.com", "api.lingyiwanwu.com", "api.minimax.cn",
            "api.mistral.ai", "api.moonshot.cn", "api.openai.com", "api.together.xyz",
            "api.x.ai", "api.xiaomimimo.com", "ark.cn-beijing.volces.com",
            "dashscope.aliyuncs.com", "generativelanguage.googleapis.com", "open.bigmodel.cn",
            "opencode.ai", "openrouter.ai");
}
