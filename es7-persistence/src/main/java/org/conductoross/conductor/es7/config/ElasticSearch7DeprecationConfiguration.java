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

import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;

/**
 * Deprecation stub for Elasticsearch 7.x support, removed in Conductor 4.0.0.
 *
 * <p>Activates when a deployment still selects Elasticsearch 7, i.e. {@code
 * conductor.indexing.type=elasticsearch} together with an explicit {@code
 * conductor.elasticsearch.version=7}. The generic {@code elasticsearch} selector on its own keeps
 * working and now resolves to Elasticsearch 8.
 *
 * <p>The Elasticsearch 7.x implementation is archived at <a
 * href="https://github.com/conductor-oss/conductor-es7-persistence">conductor-es7-persistence</a>.
 */
@Configuration
@Conditional(ElasticSearch7DeprecationConfiguration.ElasticSearchV7Selected.class)
public class ElasticSearch7DeprecationConfiguration {

    static final String MIGRATION_MESSAGE =
            "\n"
                    + "╔════════════════════════════════════════════════════════════════════════════╗\n"
                    + "║  CONFIGURATION ERROR: Elasticsearch 7.x support was removed in 4.0.0       ║\n"
                    + "╠════════════════════════════════════════════════════════════════════════════╣\n"
                    + "║                                                                            ║\n"
                    + "║  The Elasticsearch 7 client carries CVE-2025-37731 and is no longer        ║\n"
                    + "║  shipped with Conductor.                                                   ║\n"
                    + "║                                                                            ║\n"
                    + "║  REQUIRED ACTION: Upgrade to Elasticsearch 8.x                             ║\n"
                    + "║                                                                            ║\n"
                    + "║  FROM:                                                                     ║\n"
                    + "║    conductor.indexing.type=elasticsearch                                   ║\n"
                    + "║    conductor.elasticsearch.version=7                                       ║\n"
                    + "║                                                                            ║\n"
                    + "║  TO:                                                                       ║\n"
                    + "║    conductor.indexing.type=elasticsearch8                                  ║\n"
                    + "║                                                                            ║\n"
                    + "║  All other conductor.elasticsearch.* properties remain the same.           ║\n"
                    + "║                                                                            ║\n"
                    + "║  Need ES7 for now? Stay on Conductor 3.x.                                  ║\n"
                    + "║  Legacy code: github.com/conductor-oss/conductor-es7-persistence           ║\n"
                    + "║                                                                            ║\n"
                    + "╚════════════════════════════════════════════════════════════════════════════╝\n";

    @PostConstruct
    public void failWithMigrationMessage() {
        throw new IllegalStateException(MIGRATION_MESSAGE);
    }

    static class ElasticSearchV7Selected extends AllNestedConditions {

        ElasticSearchV7Selected() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @SuppressWarnings("unused")
        @ConditionalOnProperty(name = "conductor.indexing.type", havingValue = "elasticsearch")
        static class elasticsearchIndexingType {}

        @SuppressWarnings("unused")
        @ConditionalOnProperty(name = "conductor.elasticsearch.version", havingValue = "7")
        static class explicitVersion7 {}
    }
}
