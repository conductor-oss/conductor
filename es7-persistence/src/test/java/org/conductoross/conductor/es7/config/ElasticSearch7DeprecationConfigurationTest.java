/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.conductoross.conductor.es7.config;

import org.junit.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class ElasticSearch7DeprecationConfigurationTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner()
                    .withUserConfiguration(ElasticSearch7DeprecationConfiguration.class);

    @Test
    public void failsStartupWhenEs7IsExplicitlySelected() {
        runner.withPropertyValues(
                        "conductor.indexing.type=elasticsearch",
                        "conductor.elasticsearch.version=7")
                .run(
                        context -> {
                            Throwable failure = context.getStartupFailure();
                            assertNotNull(failure);
                            Throwable root = rootCause(failure);
                            assertTrue(root instanceof IllegalStateException);
                            assertEquals(
                                    ElasticSearch7DeprecationConfiguration.MIGRATION_MESSAGE,
                                    root.getMessage());
                        });
    }

    @Test
    public void genericElasticsearchSelectorWithoutVersionStartsCleanly() {
        runner.withPropertyValues("conductor.indexing.type=elasticsearch")
                .run(context -> assertStubInactive(context.getStartupFailure(), context));
    }

    @Test
    public void elasticsearchSelectorWithVersion8StartsCleanly() {
        runner.withPropertyValues(
                        "conductor.indexing.type=elasticsearch",
                        "conductor.elasticsearch.version=8")
                .run(context -> assertStubInactive(context.getStartupFailure(), context));
    }

    @Test
    public void elasticsearch8SelectorStartsCleanly() {
        runner.withPropertyValues(
                        "conductor.indexing.type=elasticsearch8",
                        "conductor.elasticsearch.version=7")
                .run(context -> assertStubInactive(context.getStartupFailure(), context));
    }

    @Test
    public void noIndexingTypeStartsCleanly() {
        runner.run(context -> assertStubInactive(context.getStartupFailure(), context));
    }

    @Test
    public void messageNamesTheMigrationPathAndArchive() {
        String message = ElasticSearch7DeprecationConfiguration.MIGRATION_MESSAGE;
        assertTrue(message.contains("conductor.indexing.type=elasticsearch8"));
        assertTrue(message.contains("conductor.elasticsearch.version=7"));
        assertTrue(message.contains("github.com/conductor-oss/conductor-es7-persistence"));
        assertTrue(message.split("\n").length < 30);
    }

    private static void assertStubInactive(
            Throwable failure,
            org.springframework.boot.test.context.assertj.AssertableApplicationContext context) {
        assertEquals(null, failure);
        assertFalse(context.containsBean("elasticSearch7DeprecationConfiguration"));
    }

    private static Throwable rootCause(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t;
    }
}
