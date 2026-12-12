package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.CpApplication;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.hibernate.jpa.boot.spi.JpaSettings;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;
import org.springframework.test.context.MergedContextConfiguration;

public final class SessionConfigSnapshotTestCustomizer implements ContextCustomizerFactory {
    static final String BEAN_NAME = "sessionConfigSnapshotHibernateCustomizer";
    @Override
    public ContextCustomizer createContextCustomizer(
            Class<?> testClass, List<ContextConfigurationAttributes> configAttributes) {
        return new Customizer();
    }
    static final class Customizer implements ContextCustomizer {
        @Override
        public void customizeContext(ConfigurableApplicationContext context,
                                     MergedContextConfiguration mergedConfig) {
            if (!Arrays.asList(mergedConfig.getClasses()).contains(CpApplication.class)) {
                return;
            }
            if (!(context.getBeanFactory() instanceof BeanDefinitionRegistry registry)) {
                return;
            }
            if (registry.containsBeanDefinition(BEAN_NAME)) {
                return;
            }
            RootBeanDefinition definition =
                    new RootBeanDefinition(SessionSnapshotHibernateCustomizer.class);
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
    static final class SessionSnapshotHibernateCustomizer
            implements HibernatePropertiesCustomizer {
        @Override
        public void customize(Map<String, Object> properties) {
            Object existing = properties.get(JpaSettings.INTEGRATOR_PROVIDER);
            properties.put(JpaSettings.INTEGRATOR_PROVIDER,
                    (org.hibernate.jpa.boot.spi.IntegratorProvider) () -> {
                        var integrators =
                                new java.util.ArrayList<org.hibernate.integrator.spi.Integrator>();
                        if (existing instanceof org.hibernate.jpa.boot.spi.IntegratorProvider provider) {
                            integrators.addAll(provider.getIntegrators());
                        }
                        integrators.add(new SessionConfigSnapshotIntegrator());
                        return integrators;
                    });
        }
    }
}
