package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.CpApplication;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;
import org.springframework.test.context.MergedContextConfiguration;

public final class TestFixtureContextCustomizer implements ContextCustomizerFactory {
    static final String BEAN_NAME = "workspaceFixture";
    @Override
    public ContextCustomizer createContextCustomizer(
            Class<?> testClass, List<ContextConfigurationAttributes> configAttributes) {
        return new FixtureCustomizer();
    }
    static final class FixtureCustomizer implements ContextCustomizer {
        @Override
        public void customizeContext(ConfigurableApplicationContext context,
                                     MergedContextConfiguration mergedConfig) {
            TestClasspathGuard.reportIfClasspathChanged();
            if (!Arrays.asList(mergedConfig.getClasses()).contains(CpApplication.class)) {
                return; // sliced/probe contexts do not host the fixture
            }
            if (!(context.getBeanFactory() instanceof BeanDefinitionRegistry registry)) {
                return;
            }
            if (registry.containsBeanDefinition(BEAN_NAME)) {
                return;
            }
            RootBeanDefinition definition = new RootBeanDefinition(WorkspaceFixture.class);
            definition.setLazyInit(true);
            registry.registerBeanDefinition(BEAN_NAME, definition);
        }
        @Override
        public boolean equals(Object other) {
            return other != null && getClass() == other.getClass();
        }
        @Override
        public int hashCode() {
            return getClass().hashCode();
        }
    }
}
