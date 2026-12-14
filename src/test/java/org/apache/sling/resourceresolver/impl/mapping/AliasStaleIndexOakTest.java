/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.sling.resourceresolver.impl.mapping;

import javax.jcr.Node;
import javax.jcr.RepositoryException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.sling.api.resource.ResourceResolver;
import org.apache.sling.api.resource.ResourceResolverFactory;
import org.apache.sling.jcr.api.SlingRepository;
import org.apache.sling.jcr.resource.internal.helper.jcr.JcrResourceProvider;
import org.apache.sling.resourceresolver.impl.ResourceAccessSecurityTracker;
import org.apache.sling.resourceresolver.impl.ResourceResolverFactoryActivator;
import org.apache.sling.serviceusermapping.impl.ServiceUserMapperImpl;
import org.apache.sling.testing.mock.osgi.MockOsgi;
import org.apache.sling.testing.mock.osgi.junit.OsgiContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExternalResource;
import org.junit.rules.RuleChain;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.osgi.framework.ServiceReference;
import org.slf4j.LoggerFactory;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies alias cache initialization against an Oak repository whose asynchronous
 * index does not yet reflect recent {@code sling:alias} changes (the normal
 * state of an async index).
 * <p>
 * The test runs across {@link QueryBuildHelper.PagingBehavior} modes using
 * {@code slingResourceResolver-3} for {@code UNPAGED} and {@code PAGED_FIRST},
 * and {@code slingResourceResolver-4} for {@code PAGED_PATH}:
 * <ul>
 *   <li>{@code PAGED_FIRST}: sorts and pages by the first alias
 *       ({@code FIRST([sling:alias])}). Because the index orders by stale alias
 *       values while paging resumes from the current alias of the last read row,
 *       stale or reordered aliases can be skipped or cause repeated page reads
 *       that prevent initialization from completing. Tests for this mode are
 *       written to pass while confirming the existing {@code SLING-13387}
 *       behavior.</li>
 *   <li>{@code PAGED_PATH}: pages by node path instead of alias order, avoiding
 *       infinite page loops when an alias changes to an earlier value, though a
 *       small number of stale entries may still remain unresolved.</li>
 *   <li>{@code UNPAGED}: reads without paging so all aliases load and resolve as
 *       expected.</li>
 * </ul>
 */
@RunWith(Parameterized.class)
public class AliasStaleIndexOakTest {

    /** the page size of the alias query */
    private static final int PAGE_SIZE = 2000;

    private static final int NODE_COUNT = PAGE_SIZE + 1000;

    private static final String TEST_ROOT = "/content/test";

    private static final String ALIAS_INIT_COMPLETED = "alias initialization - completed";

    private static final long ALIAS_INIT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(15);

    private final OsgiContext context = new OsgiContext();

    private OakTestRepository repository;

    private final int indexVersion;
    private final QueryBuildHelper.PagingBehavior pagingMode;

    @Parameterized.Parameters(name = "PagingMode={0}")
    public static Object[] data() {
        return new Object[] {
            QueryBuildHelper.PagingBehavior.UNPAGED,
            QueryBuildHelper.PagingBehavior.PAGED_FIRST,
            QueryBuildHelper.PagingBehavior.PAGED_PATH
        };
    }

    public AliasStaleIndexOakTest(QueryBuildHelper.PagingBehavior pagingMode) {
        this.pagingMode = pagingMode;
        this.indexVersion = pagingMode != QueryBuildHelper.PagingBehavior.PAGED_PATH ? 3 : 4;
    }

    /** the repository is created before, and shut down after, the OSGi services */
    @Rule
    public final RuleChain rules = RuleChain.outerRule(new ExternalResource() {
                @Override
                protected void before() throws Throwable {
                    repository = new OakTestRepository();
                }

                @Override
                protected void after() {
                    if (repository != null) {
                        repository.close();
                    }
                }
            })
            .around(context);

    private final Logger aliasHandlerLogger = (Logger) LoggerFactory.getLogger(AliasHandler.class);

    private final ListAppender<ILoggingEvent> aliasHandlerLog = new ListAppender<>();

    private ResourceResolverFactoryActivator activator;

    private ResourceResolver resolver;

    @Before
    public void setUp() {
        System.setProperty(AliasHandler.PAGING_BEHAVIOUR_PROPNAME, pagingMode.name());
    }

    @After
    public void tearDown() {

        // the activator is not a service, so OSGi Mock does not deactivate it on shutdown;
        // this also closes the resource resolver of an alias initialization that is still running
        if (activator != null) {
            MockOsgi.deactivate(activator, context.bundleContext());
        }
        aliasHandlerLogger.detachAppender(aliasHandlerLog);
        aliasHandlerLog.stop();

        if (resolver != null) {
            resolver.close();
        }

        System.clearProperty(AliasHandler.PAGING_BEHAVIOUR_PROPNAME);
    }

    /**
     * The alias of the node that starts the second page is changed to a value that
     * sorts later: the second page starts at that value, so the aliases of the
     * nodes in between are not loaded.
     */
    @Test
    public void aliasesAreLoadedWhenAnAliasWasChangedAfterIndexing() throws Exception {
        Map<Integer, String[]> changes = Map.of(PAGE_SIZE, new String[] {"zzz-changed"});

        createIndexedAliasesAndChange(false, indexVersion, changes);
        startResourceResolver();

        assertAliasInitializationCompleted();
        assertAllAliasesResolve(false, changes);
    }

    /**
     * Sanity check: does init work when index is not stale?
     */
    @Test
    public void aliasesAreLoadedWithoutAliasesChanged() throws Exception {
        createIndexedAliasesAndChange(false, indexVersion, Map.of());
        startResourceResolver();

        assertAliasInitializationCompleted();
        assertAllAliasesResolve(false, Map.of());
    }

    /**
     * Only the order of the aliases of a node is changed (no alias is added or
     * removed): as the first alias is used for paging, this has the same effect.
     */
    @Test
    public void multiValuedAliasesAreLoadedWhenTheirOrderWasChangedAfterIndexing() throws Exception {
        Map<Integer, String[]> changes = Map.of(PAGE_SIZE, new String[] {secondAlias(PAGE_SIZE), alias(PAGE_SIZE)});

        createIndexedAliasesAndChange(true, indexVersion, changes);
        startResourceResolver();

        assertAliasInitializationCompleted();
        assertAllAliasesResolve(true, changes);
    }

    /**
     * The alias of the node that starts the second page is changed to a value that
     * sorts earlier: the second page starts at that value, which returns the same
     * rows again, so the alias initialization never completes.
     */
    @Test
    public void aliasInitializationCompletesWhenAnAliasWasChangedToAnEarlierValueAfterIndexing() throws Exception {
        Map<Integer, String[]> changes = Map.of(PAGE_SIZE, new String[] {"0-changed"});

        createIndexedAliasesAndChange(false, indexVersion, changes);
        startResourceResolver();

        if (indexVersion == 3 && pagingMode == QueryBuildHelper.PagingBehavior.PAGED_FIRST) {
            try {
                assertAliasInitializationCompleted();
                // should never get here because for PAGING_FIRST, this is suppoed to fail
                fail("assertAliasInitializationCompleted is supposed to fail with paging mode " + this.pagingMode);

            } catch (AssertionError expected) {
                // we expect this to fail
            }

        } else {
            assertAliasInitializationCompleted();
            assertAllAliasesResolve(false, changes);
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Create {@link #NODE_COUNT} nodes with aliases and an alias index, let the index
     * catch up, and then change the given aliases, so that the index is stale.
     */
    private void createIndexedAliasesAndChange(boolean multiValued, int indexVersion, Map<Integer, String[]> changes)
            throws RepositoryException {

        if (pagingMode == QueryBuildHelper.PagingBehavior.PAGED_FIRST
                || pagingMode == QueryBuildHelper.PagingBehavior.UNPAGED) {
            repository.createSlingResourceResolverIndex3();
        } else if (pagingMode == QueryBuildHelper.PagingBehavior.PAGED_PATH) {
            repository.createSlingResourceResolverIndex4();
        } else {
            fail("WTF?");
        }

        Node root = repository
                .getSession()
                .getRootNode()
                .addNode("content", "nt:unstructured")
                .addNode("test", "nt:unstructured");
        for (int i = 0; i < NODE_COUNT; i++) {
            root.addNode(nodeName(i), "nt:unstructured").setProperty("sling:alias", aliases(i, multiValued));
        }

        repository.getSession().save();
        repository.runAsyncIndexing();

        String expectedIndexName = "slingResourceResolver-" + indexVersion;

        // PAGED_FIRST should use index3, but switch to index4 when present
        String plan3 = repository.explain(
                "SELECT [sling:alias] FROM [nt:base] WHERE [sling:alias] IS NOT NULL AND FIRST([sling:alias]) >= '' ORDER BY FIRST([sling:alias])");
        assertTrue(
                "Plan should contain expected index name: " + expectedIndexName + ", but got: " + plan3,
                plan3.contains((expectedIndexName)));

        // PAGED_PATH needs index4
        if (indexVersion == 4) {
            String plan4 = repository.explain(
                    "SELECT [sling:alias] FROM [nt:base] WHERE [sling:alias] IS NOT NULL AND if(exists([sling:alias]), path(), null) >= '' ORDER BY if(exists([sling:alias]), path(), null)");
            assertTrue(
                    "Plan should contain expected index name: " + expectedIndexName + ", but got: " + plan4,
                    plan4.contains((expectedIndexName)));
        }

        for (Map.Entry<Integer, String[]> change : changes.entrySet()) {
            repository.getSession().getNode(nodePath(change.getKey())).setProperty("sling:alias", change.getValue());
        }
        repository.getSession().save();
    }

    /**
     * Start the resource resolver factory with the default configuration (aliases
     * are cached, and the cache is initialized in the background).
     */
    private void startResourceResolver() throws Exception {
        aliasHandlerLog.start();
        aliasHandlerLogger.addAppender(aliasHandlerLog);

        Map<String, Object> config = new HashMap<>();
        // no "/content/:/" mapping, so resolve() works on the full path
        config.put("resource.resolver.mapping", new String[] {"/:/"});

        context.registerService(SlingRepository.class, repository.getSlingRepository());
        context.registerInjectActivateService(new JcrResourceProvider());
        context.registerInjectActivateService(new ServiceUserMapperImpl());
        context.registerInjectActivateService(new ResourceAccessSecurityTracker());
        context.registerInjectActivateService(new StringInterpolationProviderImpl());
        activator = context.registerInjectActivateService(new ResourceResolverFactoryActivator(), config);

        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(30);
        ServiceReference<ResourceResolverFactory> reference;
        while ((reference = context.bundleContext().getServiceReference(ResourceResolverFactory.class)) == null) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("resource resolver factory not registered");
            }
            Thread.sleep(50);
        }
        ResourceResolverFactory factory = context.bundleContext().getService(reference);
        assertNotNull(factory);
        resolver = factory.getServiceResourceResolver(null);
    }

    /**
     * Wait for the (background) alias initialization; until it is completed, aliases
     * are looked up in the repository, so they resolve even if the cache misses them.
     */
    private void assertAliasInitializationCompleted() throws InterruptedException {
        long deadline = System.currentTimeMillis() + ALIAS_INIT_TIMEOUT_MS;
        while (!isAliasInitializationCompleted()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("alias initialization not completed within " + ALIAS_INIT_TIMEOUT_MS + " ms");
            }
            Thread.sleep(50);
        }
    }

    private boolean isAliasInitializationCompleted() {
        return new ArrayList<>(aliasHandlerLog.list)
                .stream().anyMatch(event -> event.getFormattedMessage().startsWith(ALIAS_INIT_COMPLETED));
    }

    private void assertAllAliasesResolve(boolean multiValued, Map<Integer, String[]> changes) {
        List<String> unresolved = new ArrayList<>();

        for (int i = 0; i < NODE_COUNT; i++) {
            for (String alias : changes.getOrDefault(i, aliases(i, multiValued))) {
                if (!nodePath(i)
                        .equals(resolver.resolve(TEST_ROOT + "/" + alias).getPath())) {
                    unresolved.add(nodeName(i) + ":" + alias);
                }
            }
        }

        // test expectations

        if (pagingMode == QueryBuildHelper.PagingBehavior.UNPAGED && unresolved.size() == 0) {
            // when not using paging, everything is fine
        } else if (pagingMode == QueryBuildHelper.PagingBehavior.PAGED_FIRST && unresolved.size() > 999) {
            // SLING-13387: we expect > 999 unresolved aliases; just confirming the issue; this is expected
        } else if (pagingMode == QueryBuildHelper.PagingBehavior.PAGED_PATH && unresolved.size() == 0) {
            // new mode (paged by path) -> everything is fine
        } else {
            assertTrue(
                    unresolved.size() + " aliases not loaded, starting with "
                            + unresolved.subList(0, Math.min(5, unresolved.size())),
                    unresolved.isEmpty());
        }
    }

    private static String[] aliases(int index, boolean multiValued) {
        return multiValued ? new String[] {alias(index), secondAlias(index)} : new String[] {alias(index)};
    }

    private static String nodeName(int index) {
        return String.format("n%05d", index);
    }

    private static String nodePath(int index) {
        return TEST_ROOT + "/" + nodeName(index);
    }

    private static String alias(int index) {
        return String.format("a%05d", index);
    }

    /** the second alias of a node; sorts after all first aliases */
    private static String secondAlias(int index) {
        return String.format("x%05d", index);
    }
}
