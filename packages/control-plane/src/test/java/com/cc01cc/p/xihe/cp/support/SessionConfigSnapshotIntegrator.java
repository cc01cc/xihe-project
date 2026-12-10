package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.spi.BootstrapContext;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PreInsertEvent;
import org.hibernate.event.spi.PreInsertEventListener;
import org.hibernate.integrator.spi.Integrator;
import org.hibernate.persister.entity.EntityPersister;
import org.hibernate.service.spi.SessionFactoryServiceRegistry;

/**
 * Test-only Hibernate {@link Integrator}: gives every {@link Session} insert a legal
 * {@code config_snapshot} when the fixture left it {@code null}.
 *
 * <p><b>Why an integrator instead of editing fixtures.</b> V208 makes
 * {@code sessions.config_snapshot} NOT NULL. Production writes it in
 * {@code SessionService}/{@code SessionConfigSnapshotService}, but 239 test call sites build
 * {@code new Session(...)} and persist through a repository. There are no dominant shared helper
 * (the biggest are per-class {@code setUp}/{@code fixture}/{@code newSession} methods with 1–28
 * sites each), so a per-helper patch would touch 156 files and still miss the next fixture
 * someone writes. Hooking the entity's insert path fixes the invariant once, at the one place
 * every creation route converges on, and covers raw fixture code without changing production.</p>
 *
 * <p>The listener writes into {@link PreInsertEvent#getState()} — the array the insert action
 * actually binds — as well as the entity, so the database row and the persisted object agree.
 * The list of {@link PreInsertEvent} listeners is safe here because Hibernate 6/7 fires the
 * annotation {@code @PrePersist} lifecycle separately; this does not suppress it.</p>
 *
 * <p>Only the insert path is hooked. A detached fixture that is saved twice re-attaches through
 * {@code merge}, which reads the object's own state — the one such fixture is fixed at its
 * call site instead.</p>
 *
 * <p>Registered through {@code hibernate.integrator_provider} by
 * {@link SessionConfigSnapshotTestCustomizer}, from {@code META-INF/spring.factories}; it only
 * exists on the test classpath, so production contexts never see it.</p>
 */
final class SessionConfigSnapshotIntegrator implements Integrator {

    /** Entity names this integrator owns; other entities' inserts pass through untouched. */
    private static final String SESSIONS_ENTITY = "com.cc01cc.p.xihe.cp.chat.entity.Session";

    @Override
    public void integrate(Metadata metadata, BootstrapContext bootstrapContext,
                          SessionFactoryImplementor sessionFactory) {
        EventListenerRegistry listeners =
                sessionFactory.getServiceRegistry().getService(EventListenerRegistry.class);
        listeners.prependListeners(EventType.PRE_INSERT, new SessionSnapshotListener());
    }

    @Override
    public void disintegrate(SessionFactoryImplementor sessionFactory,
                             SessionFactoryServiceRegistry serviceRegistry) {
        // Nothing owned by this integrator survives the factory.
    }

    private static final class SessionSnapshotListener implements PreInsertEventListener {

        @Override
        public boolean onPreInsert(PreInsertEvent event) {
            Object entity = event.getEntity();
            if (!owns(event.getPersister()) || !(entity instanceof Session session)) {
                return false;
            }
            if (SessionConfigSnapshotFixtures.isLegal(session.getConfigSnapshot())) {
                return false;
            }
            var snapshot = SessionConfigSnapshotFixtures.minimal();
            session.setConfigSnapshot(snapshot);
            EntityPersister persister = event.getPersister();
            String[] names = persister.getPropertyNames();
            Object[] state = event.getState();
            for (int index = 0; index < names.length; index++) {
                if ("configSnapshot".equals(names[index]) && index < state.length) {
                    state[index] = snapshot;
                }
            }
            return false;
        }
    }

    /** True only for a fixture that is genuinely the Session entity (guards future renames). */
    private static boolean owns(EntityPersister persister) {
        return SESSIONS_ENTITY.equals(persister.getEntityName());
    }
}
