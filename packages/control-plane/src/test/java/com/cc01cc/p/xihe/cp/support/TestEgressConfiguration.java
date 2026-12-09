package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.egress.OutboundUrlPolicy;
import com.cc01cc.p.xihe.cp.egress.TestOutboundUrlPolicies;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Integration contexts must not depend on the host resolver: a corporate/DNS-proxy sinkhole maps
 * every fixture hostname into a private range the egress policy correctly blocks. The policy
 * classification itself stays pinned by {@code OutboundUrlPolicyTest}; every other test gets the
 * same fixed public answer (loopback and literal RFC1918 addresses keep their real value).
 */
@TestConfiguration
public class TestEgressConfiguration {

    @Bean
    @Primary
    OutboundUrlPolicy testOutboundUrlPolicy(
            @Value("${cp.egress.web-fetch-allowed-hosts:}") String webFetchAllowedHosts) {
        return TestOutboundUrlPolicies.publicResolver(
                EGRESS_TEST_ALLOWED_HOSTS, true, webFetchAllowedHosts);
    }

    /**
     * Integration fixtures still use the deterministic public resolver; the product policy itself
     * reads provider-egress from the database, so context tests do not need an allowlist property.
     * Keep the fixture list broad for existing provider tests, while loopback stays explicit.
     */
    private static final String EGRESS_TEST_ALLOWED_HOSTS = String.join(",",
            "provider.invalid", "127.0.0.1", "localhost",
            "api.anthropic.com", "api.baichuan-ai.com", "api.cohere.ai", "api.deepseek.com",
            "api.fireworks.ai", "api.groq.com", "api.lingyiwanwu.com", "api.minimax.cn",
            "api.mistral.ai", "api.moonshot.cn", "api.openai.com", "api.together.xyz",
            "api.x.ai", "api.xiaomimimo.com", "ark.cn-beijing.volces.com",
            "dashscope.aliyuncs.com", "generativelanguage.googleapis.com", "open.bigmodel.cn",
            "opencode.ai", "openrouter.ai");
}
