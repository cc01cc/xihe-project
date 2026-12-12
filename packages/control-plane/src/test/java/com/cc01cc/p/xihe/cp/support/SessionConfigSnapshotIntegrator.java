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

final class SessionConfigSnapshotIntegrator implements Integrator {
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
    private static boolean owns(EntityPersister persister) {
        return SESSIONS_ENTITY.equals(persister.getEntityName());
    }
}
