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

/**
 * Registers the test-only {@link SessionConfigSnapshotIntegrator} on every Spring test context
 * built from {@link CpApplication}.
 *
 * <p>Why a {@link HibernatePropertiesCustomizer} bean instead of a {@code META-INF/services}
 * entry: the suite is a mix of {@code @SpringBootTest}, sliced and plain unit contexts, and
 * {@code cpBuild} / Surefire start many factories from one JVM. A context-scoped bean is installed
 * exactly when Boot builds that context's {@code EntityManagerFactory}, then discarded with it —
 * no global JVM state to leak, no factory left with a listener it did not ask for.</p>
 *
 * <p>The bean is registered only for contexts whose configuration classes include
 * {@link CpApplication} (the full application), matching {@link TestFixtureContextCustomizer}'s
 * rule; slices that mock the persistence layer are untouched.</p>
 */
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

    /** Boot calls this while building the {@code EntityManagerFactory}. */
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
