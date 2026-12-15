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

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;

import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.apache.sling.api.resource.ValueMap;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Utility class for running paged queries.
 */
public class PagedQueryIterator implements Iterator<Resource> {

    /** default log, using MapEntries for backwards compatibility */
    private final Logger log = LoggerFactory.getLogger(PagedQueryIterator.class);

    private final String subject;
    private final String propertyName;
    private final QueryBuildHelper.PagingBehavior pagingBehavior;
    private final ResourceResolver resolver;
    private final String query;
    private final int pageSize;
    private final String[] defaultValue = new String[0];

    private String lastKey = "";
    private String lastValue = null;
    private Iterator<Resource> it;
    private int count = 0;
    private int indexInPage = 0;
    private int page = 0;
    private Resource next = null;
    private int largestPage = 0;
    private String largestKeyValue = "";
    private int largestKeyCount = 0;
    private int currentKeyCount = 0;

    /**
     * @param subject name of the query, will be used only for logging
     * @param propertyName name of multivalued string property to query on (used for diagnostics)
     * @param resolver resource resolver
     * @param query query string in SQL2 syntax
     * @param pageSize page size (start a new query after page size is exceeded)
     */
    public PagedQueryIterator(
            String subject,
            String propertyName,
            QueryBuildHelper.PagingBehavior pagingBehavior,
            ResourceResolver resolver,
            String query,
            int pageSize) {
        this.subject = subject;
        this.propertyName = propertyName;
        this.pagingBehavior = pagingBehavior;
        this.resolver = resolver;
        this.query = query;
        this.pageSize = pageSize;
        nextPage();
    }

    private void nextPage() {
        count = 0;
        indexInPage = 0;
        String formattedQuery = String.format(query, QueryBuildHelper.escapeString(lastKey));
        log.debug("start {} query (page {}): {}", subject, page, formattedQuery);
        long queryStart = System.nanoTime();
        this.it = resolver.findResources(formattedQuery, "JCR-SQL2");
        long queryElapsed = System.nanoTime() - queryStart;
        log.debug("end {} query (page {}); elapsed {}ms", subject, page, TimeUnit.NANOSECONDS.toMillis(queryElapsed));
        page += 1;
    }

    // Returns diagnostic information when the property has an unexpected type (empty when nothing to report)
    private String getDiagInformationWhenNotString(Resource resource) {
        if (pagingBehavior == QueryBuildHelper.PagingBehavior.PAGED_PATH) {
            return ""; // no check needed as paging happens by path, not property value
        } else {
            Object value = resource.getValueMap().get(propertyName);
            if (value == null || value instanceof String[] || value instanceof String) {
                // all good: it's a string (or string array)
                return "";
            } else {
                // it's unexpected as property value, return dianostics
                return " (type: '" + value.getClass() + "')";
            }
        }
    }

    private void logUnexpectedOrder(String value, String reasonClause, String expected, Resource resource) {
        log.warn(
                "unexpected query result at index {} in page {}, property name '{}', got '{}'{}, " + reasonClause
                        + " (the async index may not yet reflect the current property value)",
                indexInPage,
                page - 1, // page is incremented in nextPage(), so active page index is page - 1
                propertyName,
                value,
                getDiagInformationWhenNotString(resource), // adds type info if the property is not a string/string[]
                expected);
    }

    // Check that incoming values stay non-decreasing (sorted) during paged iteration
    private void sanityChecksOnResult(Resource resource, String value) {
        // Verify the result is at or after the paging cursor (lastKey) used to build this page's query
        if (value.compareTo(lastKey) < 0) {
            logUnexpectedOrder(value, "despite querying for >= '{}'", lastKey, resource);
        }

        // Verify the stream did not step backward relative to the immediately preceding item
        if (lastValue != null && value.compareTo(lastValue) < 0) {
            logUnexpectedOrder(value, "last value was '{}'", lastValue, resource);
        }
    }

    private Resource getNext() throws NoSuchElementException {
        Resource resource = it.next();
        count += 1;
        indexInPage += 1;

        String value = null;

        if (pagingBehavior == QueryBuildHelper.PagingBehavior.PAGED_PATH) {
            value = resource.getPath();
        } else {
            // first value of multivalued property
            ValueMap valueMap = resource.getValueMap();
            String[] values = valueMap.get(propertyName, defaultValue);
            if (values.length > 0) {
                value = values[0];
            }
        }

        if (value != null) {
            sanityChecksOnResult(resource, value);

            // keep information about large key counts
            if (value.equals(lastValue)) {
                currentKeyCount += 1;
            } else {
                if (currentKeyCount > largestKeyCount) {
                    largestKeyCount = currentKeyCount + 1;
                    largestKeyValue = lastValue;
                }
                currentKeyCount = 0;
            }

            // start next page?
            if (count > pageSize && !value.equals(lastValue)) {
                updatePageStats();
                lastKey = value;
                nextPage();
                return getNext();
            }

            lastValue = value;
        } else {
            // Oops? No value returned?
            log.warn(
                    "Query result does not contain expected value on '{}' for ('{}'/{})",
                    resource.getPath(),
                    propertyName,
                    pagingBehavior);
        }

        return resource;
    }

    @Override
    public boolean hasNext() {
        if (next == null) {
            try {
                next = getNext();
            } catch (NoSuchElementException ex) {
                if (currentKeyCount > largestKeyCount) {
                    largestKeyCount = currentKeyCount + 1;
                    largestKeyValue = lastValue;
                }
                updatePageStats();
                // there are no more
                next = null;
            }
        }
        return next != null;
    }

    @Override
    public Resource next() throws NoSuchElementException {
        Resource result = next != null ? next : getNext();
        next = null;
        return result;
    }

    private void updatePageStats() {
        largestPage = Math.max(largestPage, count - 1);
        log.debug(
                "read {} query (page {}); {} entries, last key was: {}, largest page so far: {}",
                subject,
                page - 1,
                count,
                lastKey,
                largestPage);
    }

    public @NotNull String getStatistics() {
        return String.format(" (max. page size: %d, number of pages: %d)", largestPage, page);
    }

    public @NotNull String getWarning() {
        int warnAt = pageSize * 10;
        if (largestKeyCount > warnAt) {
            return String.format(
                    "Largest number of %s entries with the same 'first' selector exceeds expectation of %d (value '%s' appears %d times)",
                    subject, warnAt, largestKeyValue, largestKeyCount);
        } else {
            return "";
        }
    }
}
