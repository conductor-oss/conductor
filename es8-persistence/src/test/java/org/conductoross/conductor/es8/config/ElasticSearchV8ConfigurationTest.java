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
package org.conductoross.conductor.es8.config;

import org.junit.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ElasticSearchV8ConfigurationTest {

    @Test
    public void rejectsElasticSearch7Version() {
        MockEnvironment env =
                new MockEnvironment().withProperty("conductor.elasticsearch.version", "7");
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> ElasticSearchV8Configuration.rejectElasticSearch7(env));
        assertEquals(ElasticSearchV8Configuration.ES7_REMOVED_MESSAGE, e.getMessage());
    }

    @Test
    public void rejectsElasticSearch7VersionWithWhitespace() {
        MockEnvironment env =
                new MockEnvironment().withProperty("conductor.elasticsearch.version", " 7 ");
        assertThrows(
                IllegalStateException.class,
                () -> ElasticSearchV8Configuration.rejectElasticSearch7(env));
    }

    @Test
    public void acceptsElasticSearch8Version() {
        ElasticSearchV8Configuration.rejectElasticSearch7(
                new MockEnvironment().withProperty("conductor.elasticsearch.version", "8"));
    }

    @Test
    public void acceptsMissingVersion() {
        ElasticSearchV8Configuration.rejectElasticSearch7(new MockEnvironment());
    }

    @Test
    public void contextFailsToStartForElasticSearch7Config() {
        new ApplicationContextRunner()
                .withUserConfiguration(ElasticSearchV8Configuration.class)
                .withPropertyValues(
                        "conductor.indexing.enabled=true",
                        "conductor.indexing.type=elasticsearch",
                        "conductor.elasticsearch.version=7")
                .run(
                        context -> {
                            Throwable failure = context.getStartupFailure();
                            assertTrue(failure != null);
                            Throwable root = failure;
                            while (root.getCause() != null) {
                                root = root.getCause();
                            }
                            assertEquals(
                                    ElasticSearchV8Configuration.ES7_REMOVED_MESSAGE,
                                    root.getMessage());
                        });
    }

    @Test
    public void contextSkipsGuardWhenEs8NotSelected() {
        new ApplicationContextRunner()
                .withUserConfiguration(ElasticSearchV8Configuration.class)
                .withPropertyValues(
                        "conductor.indexing.type=opensearch3", "conductor.elasticsearch.version=7")
                .run(context -> assertNull(context.getStartupFailure()));
    }
}
