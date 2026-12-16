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

import javax.jcr.Credentials;
import javax.jcr.Node;
import javax.jcr.Repository;
import javax.jcr.RepositoryException;
import javax.jcr.Session;
import javax.jcr.SimpleCredentials;
import javax.jcr.Value;
import javax.jcr.query.InvalidQueryException;
import javax.jcr.query.Query;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ch.qos.logback.classic.Level;
import org.apache.jackrabbit.api.JackrabbitRepository;
import org.apache.jackrabbit.oak.Oak;
import org.apache.jackrabbit.oak.jcr.Jcr;
import org.apache.jackrabbit.oak.plugins.index.AsyncIndexUpdate;
import org.apache.jackrabbit.oak.plugins.index.CompositeIndexEditorProvider;
import org.apache.jackrabbit.oak.plugins.index.counter.NodeCounterEditorProvider;
import org.apache.jackrabbit.oak.plugins.index.lucene.LuceneIndexEditorProvider;
import org.apache.jackrabbit.oak.plugins.index.lucene.LuceneIndexProvider;
import org.apache.jackrabbit.oak.plugins.memory.MemoryNodeStore;
import org.apache.jackrabbit.oak.query.QueryEngineSettings;
import org.apache.jackrabbit.oak.spi.commit.Observer;
import org.apache.jackrabbit.oak.spi.query.QueryIndexProvider;
import org.apache.sling.jcr.api.SlingRepository;
import org.slf4j.LoggerFactory;

/**
 * An in-memory Oak repository (with the Lucene index provider) for tests that
 * need the real query engine, exposed as a {@link SlingRepository} so that the
 * JCR resource provider can be used on top of it.
 * <p>
 * Lucene indexes on the {@value #ASYNC_LANE} lane are only updated when
 * {@link #runAsyncIndexing()} is called, so a test controls exactly when the
 * index catches up with the repository (and can therefore test with a stale
 * index).
 */
public class OakTestRepository implements AutoCloseable {

    static final String ASYNC_LANE = "async";

    private static final String ADMIN = "admin";

    /**
     * Log levels while the repository is open: Oak logs a lot at debug level (the
     * default when running the tests), and the tests resolve thousands of paths.
     */
    private static final Map<String, Level> LOG_LEVELS = Map.of(
            "org.apache.jackrabbit", Level.WARN,
            "org.apache.lucene", Level.WARN,
            "org.apache.sling", Level.INFO);

    private final Map<ch.qos.logback.classic.Logger, Level> previousLogLevels = new HashMap<>();

    private final MemoryNodeStore nodeStore = new MemoryNodeStore();
    private final LuceneIndexProvider indexProvider = new LuceneIndexProvider();
    private final LuceneIndexEditorProvider indexEditorProvider = new LuceneIndexEditorProvider();
    private final AsyncIndexUpdate asyncIndexUpdate;
    private final Repository repository;
    private final Session session;

    OakTestRepository() throws RepositoryException {
        this(new QueryEngineSettings().getLimitInMemory());
    }

    /**
     * @param limitInMemory the maximum number of rows the query engine sorts in
     *     memory; a query that needs to sort more rows (because no index can sort
     *     them) fails with an {@link UnsupportedOperationException}
     */
    OakTestRepository(long limitInMemory) throws RepositoryException {
        LOG_LEVELS.forEach((name, level) -> {
            ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(name);
            previousLogLevels.put(logger, logger.getLevel());
            logger.setLevel(level);
        });
        QueryEngineSettings querySettings = new QueryEngineSettings();
        querySettings.setLimitInMemory(limitInMemory);
        Oak oak = new Oak(nodeStore);
        repository = new Jcr(oak)
                .with((QueryIndexProvider) indexProvider)
                .with((Observer) indexProvider)
                .with(indexEditorProvider)
                .with(querySettings)
                .createRepository();
        // the default content has an async node counter index as well
        asyncIndexUpdate = new AsyncIndexUpdate(
                ASYNC_LANE,
                nodeStore,
                CompositeIndexEditorProvider.compose(List.of(indexEditorProvider, new NodeCounterEditorProvider())));
        session = loginAdmin(null);
        session.getWorkspace()
                .getNamespaceRegistry()
                .registerNamespace("sling", "http://sling.apache.org/jcr/sling/1.0");
    }

    /**
     * @return an admin session, used by the tests to create content
     */
    Session getSession() {
        return session;
    }

    /**
     * @return the repository as a {@link SlingRepository}; all service logins
     *     get an admin session
     */
    SlingRepository getSlingRepository() {
        return new OakSlingRepository();
    }

    /**
     * Let the async lane catch up with the current repository state.
     */
    void runAsyncIndexing() {
        asyncIndexUpdate.run();
        if (asyncIndexUpdate.isFailing()) {
            throw new IllegalStateException("async indexing failed");
        }
    }

    /**
     * @return whether the query engine supports the given condition (for example,
     *     the {@code if()} and {@code exists()} functions were added in OAK-12406)
     */
    boolean supportsCondition(String condition) throws RepositoryException {
        try {
            explain("SELECT * FROM [nt:base] WHERE " + condition);
            return true;
        } catch (InvalidQueryException e) {
            return false;
        }
    }

    /**
     * Idempotently creates or updates the {@code slingResourceResolver-3} asynchronous Lucene index
     * under {@code /oak:index} for resource resolver initialization.
     * <p>
     * This is the index used in AEM (as of end of 2025), thus the very specific naming (as
     * obtained from {@code /oak:index/slingResourceResolver-3.infinity.json})
     */
    void createSlingResourceResolverIndex3() throws RepositoryException {
        String indexName = "slingResourceResolver-3";
        Node oakIndex = session.getNode("/oak:index");
        Node index = oakIndex.hasNode(indexName)
                ? oakIndex.getNode(indexName)
                : oakIndex.addNode(indexName, "oak:QueryIndexDefinition");

        index.setProperty("compatVersion", 2L);
        index.setProperty("costPerEntry", 0.95d);
        index.setProperty("type", "lucene");
        index.setProperty("evaluatePathRestrictions", true);
        index.setProperty("excludedPaths", new String[] {"/jcr:system"});

        // Index definition in AEM has "false"
        index.setProperty("reindex", false);

        // difference to index deployed in AEM: only "async" lane, AEM also has "nrt"; adding "nrt"
        // causes the tests in AliasStaleIndexOakTest to pass when they are supposed to fail. It is
        // not set here because it makes it easier to reproduce the problem
        index.setProperty("async", new String[] {ASYNC_LANE /*, "nrt" */});

        // tags property actually not used because selectionPolicy is not set.
        // probably leftover from when the exact shape of the index was discussed.
        index.setProperty("tags", new String[] {"slingResourceResolver"});

        if (index.hasNode("indexRules")) {
            index.getNode("indexRules").remove();
        }
        Node properties = index.addNode("indexRules", "nt:unstructured")
                .addNode("nt:base")
                .addNode("properties");

        addPropertyRule(properties, "vanityPath", "sling:vanityPath", null, false);
        addPropertyRule(properties, "firstVanityPath", null, "first([sling:vanityPath])", true);
        addPropertyRule(properties, "alias", "sling:alias", null, false);
        addPropertyRule(properties, "firstAlias", null, "first([sling:alias])", true);

        session.save();
    }

    void createSlingResourceResolverIndex4() throws RepositoryException {
        String indexName = "slingResourceResolver-4";
        Node oakIndex = session.getNode("/oak:index");
        Node index = oakIndex.hasNode(indexName)
                ? oakIndex.getNode(indexName)
                : oakIndex.addNode(indexName, "oak:QueryIndexDefinition");

        index.setProperty("compatVersion", 2L);
        index.setProperty("costPerEntry", 0.95d);
        index.setProperty("type", "lucene");
        index.setProperty("evaluatePathRestrictions", true);
        index.setProperty("excludedPaths", new String[] {"/jcr:system"});

        // Index definition in AEM has "false"
        index.setProperty("reindex", false);

        // difference to index deployed in AEM: only "async" lane, AEM also has "nrt"; adding "nrt"
        // causes the tests in AliasStaleIndexOakTest to pass when they are supposed to fail. It is
        // not set here because it makes it easier to reproduce the problem
        index.setProperty("async", new String[] {ASYNC_LANE /*, "nrt" */});

        // tags property actually not used because selectionPolicy is not set.
        // probably leftover from when the exact shape of the index was discussed.
        index.setProperty("tags", new String[] {"slingResourceResolver"});

        if (index.hasNode("indexRules")) {
            index.getNode("indexRules").remove();
        }
        Node properties = index.addNode("indexRules", "nt:unstructured")
                .addNode("nt:base")
                .addNode("properties");

        addPropertyRule(properties, "vanityPath", "sling:vanityPath", null, false);
        addPropertyRule(properties, "firstVanityPath", null, "first([sling:vanityPath])", true);
        addPropertyRule(properties, "alias", "sling:alias", null, false);
        addPropertyRule(properties, "firstAlias", null, "first([sling:alias])", true);

        // new in slingResourceResolver-4

        addPropertyRule(properties, "pathVanityPath", null, "if (exists([sling:vanityPath]), path(), null)", true);
        addPropertyRule(properties, "pathAlias", null, "if (exists([sling:alias]), path(), null)", true);

        session.save();
    }

    /**
     * Adds an {@code nt:unstructured} property definition node under an index rule's
     * {@code properties} node with {@code sync = true} and {@code type = "String"}.
     *
     * @param properties   the {@code indexRules/<nodeType>/properties} node to append to
     * @param nodeName     the child node name to create under {@code properties}
     * @param propertyName optional JCR property name to index (sets {@code name} when non-null)
     * @param function     optional Oak index function expression (sets {@code function} when non-null)
     * @param ordered      whether to set {@code ordered = true} for sort/order-by support
     * @throws RepositoryException if creating child nodes or setting JCR properties fails
     */
    private void addPropertyRule(
            Node properties, String nodeName, String propertyName, String function, boolean ordered)
            throws RepositoryException {
        Node prop = properties.addNode(nodeName, "nt:unstructured");
        if (propertyName != null) {
            prop.setProperty("name", propertyName);
        }
        if (function != null) {
            prop.setProperty("function", function);
        }
        if (ordered) {
            prop.setProperty("ordered", true);
        }
        prop.setProperty("sync", true);
        prop.setProperty("type", "String");
    }

    /**
     * @return the query plan Oak uses for the given JCR-SQL2 query
     */
    String explain(String query) throws RepositoryException {
        return session.getWorkspace()
                .getQueryManager()
                .createQuery("explain " + query, Query.JCR_SQL2)
                .execute()
                .getRows()
                .nextRow()
                .getValue("plan")
                .getString();
    }

    @Override
    public void close() {
        session.logout();
        asyncIndexUpdate.close();
        ((JackrabbitRepository) repository).shutdown();
        indexProvider.close();
        previousLogLevels.forEach(ch.qos.logback.classic.Logger::setLevel);
    }

    private Session loginAdmin(String workspace) throws RepositoryException {
        return repository.login(new SimpleCredentials(ADMIN, ADMIN.toCharArray()), workspace);
    }

    /**
     * Minimal {@link SlingRepository} on top of the Oak repository (there are no
     * service users in this repository, so service logins are admin logins).
     */
    private class OakSlingRepository implements SlingRepository {

        @Override
        public String getDefaultWorkspace() {
            return null;
        }

        @Override
        public Session loginAdministrative(String workspace) throws RepositoryException {
            return loginAdmin(workspace);
        }

        @Override
        public Session loginService(String subServiceName, String workspace) throws RepositoryException {
            return loginAdmin(workspace);
        }

        @Override
        public Session impersonateFromService(String subServiceName, Credentials credentials, String workspace)
                throws RepositoryException {
            Session admin = loginAdmin(workspace);
            try {
                return admin.impersonate(credentials);
            } finally {
                admin.logout();
            }
        }

        @Override
        public Session login(Credentials credentials, String workspace) throws RepositoryException {
            return repository.login(credentials, workspace);
        }

        @Override
        public Session login(Credentials credentials) throws RepositoryException {
            return repository.login(credentials);
        }

        @Override
        public Session login(String workspace) throws RepositoryException {
            return repository.login(workspace);
        }

        @Override
        public Session login() throws RepositoryException {
            return repository.login();
        }

        @Override
        public String[] getDescriptorKeys() {
            return repository.getDescriptorKeys();
        }

        @Override
        public boolean isStandardDescriptor(String key) {
            return repository.isStandardDescriptor(key);
        }

        @Override
        public boolean isSingleValueDescriptor(String key) {
            return repository.isSingleValueDescriptor(key);
        }

        @Override
        public Value getDescriptorValue(String key) {
            return repository.getDescriptorValue(key);
        }

        @Override
        public Value[] getDescriptorValues(String key) {
            return repository.getDescriptorValues(key);
        }

        @Override
        public String getDescriptor(String key) {
            return repository.getDescriptor(key);
        }
    }
}
