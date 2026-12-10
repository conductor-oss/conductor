/*
 * Copyright 2023 Conductor Authors.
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
package org.conductoross.conductor.es8.dao.index;

import java.time.Duration;

import org.conductoross.conductor.es8.config.ElasticSearchProperties;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit4.SpringRunner;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.config.TestObjectMapperConfiguration;

import tools.jackson.databind.ObjectMapper;

@ContextConfiguration(
        classes = {TestObjectMapperConfiguration.class, ElasticSearchTest.TestConfiguration.class})
@RunWith(SpringRunner.class)
@TestPropertySource(
        properties = {"conductor.indexing.enabled=true", "conductor.indexing.type=elasticsearch8"})
public abstract class ElasticSearchTest {

    @Configuration
    static class TestConfiguration {

        @Bean
        public ElasticSearchProperties elasticSearchProperties() {
            return new ElasticSearchProperties();
        }
    }

    // The startup timeout is a deadline, not a sleep: on an idle host ES still comes up in
    // ~15-30s and tests proceed immediately. The generous window only matters when CI runs
    // several Testcontainers-backed modules in parallel and ES boot is CPU-starved - without
    // it, the fixed default deadline turns transient contention into a hard
    // ContainerLaunchException and a wasted build.
    protected static final ElasticsearchContainer container =
            new ElasticsearchContainer(DockerImageName.parse("elasticsearch").withTag("8.19.11"))
                    .withEnv("xpack.security.enabled", "false")
                    .withEnv("discovery.type", "single-node")
                    .withEnv("ES_JAVA_OPTS", "-Xms1024m -Xmx1024m")
                    .withReuse(true)
                    .withStartupTimeout(Duration.ofMinutes(5));

    @Autowired protected ObjectMapper objectMapper;

    @Autowired protected ElasticSearchProperties properties;

    @BeforeClass
    public static void startServer() {
        try {
            DockerClientFactory.instance().client();
        } catch (Throwable t) {
            Assume.assumeNoException("Docker environment not usable for Testcontainers", t);
        }
        container.start();
    }

    @AfterClass
    public static void stopServer() {
        // Reused containers must not be stopped - the next build attaches instead of
        // paying the engine boot again. Only stop when reuse is not enabled.
        if (!org.testcontainers.utility.TestcontainersConfiguration.getInstance()
                .environmentSupportsReuse()) {
            container.stop();
        }
    }
}
