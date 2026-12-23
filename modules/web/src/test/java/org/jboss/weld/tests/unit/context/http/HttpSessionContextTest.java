/*
 * Copyright The Weld Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.jboss.weld.tests.unit.context.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.Extension;
import jakarta.enterprise.inject.spi.PassivationCapable;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import org.jboss.weld.Container;
import org.jboss.weld.bootstrap.api.ServiceRegistry;
import org.jboss.weld.bootstrap.api.helpers.SimpleServiceRegistry;
import org.jboss.weld.bootstrap.spi.BeanDeploymentArchive;
import org.jboss.weld.bootstrap.spi.Deployment;
import org.jboss.weld.bootstrap.spi.Metadata;
import org.jboss.weld.config.WeldConfiguration;
import org.jboss.weld.event.DefaultObserverNotifierFactory;
import org.jboss.weld.event.GlobalObserverNotifierService;
import org.jboss.weld.manager.BeanManagerImpl;
import org.jboss.weld.metadata.TypeStore;
import org.jboss.weld.module.ObserverNotifierFactory;
import org.jboss.weld.module.web.context.http.HttpSessionContextImpl;
import org.jboss.weld.module.web.servlet.SessionHolder;
import org.jboss.weld.resources.ClassTransformer;
import org.jboss.weld.resources.ReflectionCacheFactory;
import org.jboss.weld.resources.SharedObjectCache;
import org.jboss.weld.security.NoopSecurityServices;
import org.jboss.weld.security.spi.SecurityServices;
import org.jboss.weld.serialization.BeanIdentifierIndex;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests the association of {@link HttpSessionContextImpl} with a request whose session is invalidated by a concurrent request.
 */
public class HttpSessionContextTest {

    private static final String CONTEXT_ID = HttpSessionContextTest.class.getName();
    private static final String INDEX_HASH_ATTRIBUTE = "WELD_S_HASH";

    private final Map<String, Object> attributes = new HashMap<>();
    private final BeanIdentifierIndex index = new BeanIdentifierIndex();
    private String methodDuringWhichSessionIsInvalidated;
    private HttpServletRequest request;
    private HttpSession session;
    private HttpSessionContextImpl context;

    @Before
    public void init() {
        index.build(Set.of(stub(PassivationCapableBean.class, (name, args) -> "bean")));

        ServiceRegistry services = new SimpleServiceRegistry();
        TypeStore typeStore = new TypeStore();
        SharedObjectCache sharedObjectCache = new SharedObjectCache();
        services.add(ClassTransformer.class,
                new ClassTransformer(typeStore, sharedObjectCache, ReflectionCacheFactory.newInstance(typeStore), CONTEXT_ID));
        services.add(WeldConfiguration.class, new WeldConfiguration(services, new EmptyDeployment(services)));
        services.add(BeanIdentifierIndex.class, index);
        services.add(SecurityServices.class, NoopSecurityServices.INSTANCE);
        services.add(ObserverNotifierFactory.class, DefaultObserverNotifierFactory.INSTANCE);
        services.add(GlobalObserverNotifierService.class, new GlobalObserverNotifierService(services, CONTEXT_ID));
        Container.initialize(CONTEXT_ID, BeanManagerImpl.newRootManager(CONTEXT_ID, "root", services), services);

        session = stub(HttpSession.class, this::invokeSession);
        request = stub(HttpServletRequest.class, (name, args) -> name.equals("getSession") ? session : null);
        context = new HttpSessionContextImpl(CONTEXT_ID, index);
        SessionHolder.requestInitialized(request);
    }

    @After
    public void cleanup() {
        SessionHolder.clear();
        context.dissociate(request);
        Container.instance(CONTEXT_ID).cleanup();
    }

    @Test
    public void testSessionInvalidatedBeforeAssociation() {
        session = null;
        methodDuringWhichSessionIsInvalidated = "getAttribute";

        assertTrue(context.associate(request));
        assertNull(SessionHolder.getSessionIfExists());
    }

    @Test
    public void testSessionBeingCreatedIsKept() {
        HttpSession createdSession = session;
        session = null;

        assertTrue(context.associate(request));
        assertEquals(index.getIndexHash(), attributes.get(INDEX_HASH_ATTRIBUTE));
        assertSame(createdSession, SessionHolder.getSessionIfExists());
    }

    @Test
    public void testSessionInvalidatedBeforeIndexHashIsRead() {
        methodDuringWhichSessionIsInvalidated = "getAttribute";

        assertTrue(context.associate(request));
        assertNull(SessionHolder.getSessionIfExists());
    }

    @Test
    public void testSessionInvalidatedBeforeIndexHashIsStored() {
        methodDuringWhichSessionIsInvalidated = "setAttribute";

        assertTrue(context.associate(request));
        assertNull(SessionHolder.getSessionIfExists());
    }

    @Test
    public void testIndexHashIsStoredInValidSession() {
        assertTrue(context.associate(request));
        assertEquals(index.getIndexHash(), attributes.get(INDEX_HASH_ATTRIBUTE));
        assertSame(session, SessionHolder.getSessionIfExists());
    }

    @Test
    public void testInconsistentIndexHashIsDetected() {
        attributes.put(INDEX_HASH_ATTRIBUTE, index.getIndexHash() + 1);

        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> context.associate(request));
        assertTrue(exception.getMessage(), exception.getMessage().contains("WELD-000227"));
    }

    private Object invokeSession(String name, Object[] args) {
        if (name.equals(methodDuringWhichSessionIsInvalidated)) {
            throw new IllegalStateException("Session is invalid");
        }
        switch (name) {
            case "getAttribute":
                return attributes.get(args[0]);
            case "setAttribute":
                return attributes.put((String) args[0], args[1]);
            default:
                return null;
        }
    }

    private static <T> T stub(Class<T> type, Invocation invocation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                switch (method.getName()) {
                    case "equals":
                        return proxy == args[0];
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    default:
                        return type.getSimpleName();
                }
            }
            return invocation.invoke(method.getName(), args);
        }));
    }

    @FunctionalInterface
    private interface Invocation {

        Object invoke(String name, Object[] args);
    }

    private interface PassivationCapableBean extends Bean<Object>, PassivationCapable {
    }

    private static class EmptyDeployment implements Deployment {

        private final ServiceRegistry services;

        private EmptyDeployment(ServiceRegistry services) {
            this.services = services;
        }

        @Override
        public Collection<BeanDeploymentArchive> getBeanDeploymentArchives() {
            return Collections.emptyList();
        }

        @Override
        public BeanDeploymentArchive loadBeanDeploymentArchive(Class<?> beanClass) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ServiceRegistry getServices() {
            return services;
        }

        @Override
        public Iterable<Metadata<Extension>> getExtensions() {
            return Collections.emptyList();
        }
    }
}
