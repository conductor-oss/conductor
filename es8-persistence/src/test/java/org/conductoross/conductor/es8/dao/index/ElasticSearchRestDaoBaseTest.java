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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.time.Duration;

import org.apache.http.HttpHost;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.junit.After;
import org.junit.Before;
import org.springframework.core.retry.RetryTemplate;

public abstract class ElasticSearchRestDaoBaseTest extends ElasticSearchTest {

    protected RestClient restClient;
    protected ElasticSearchRestDAOV8 indexDAO;

    @Before
    public void setup() throws Exception {
        String httpHostAddress = container.getHttpHostAddress();
        String host = httpHostAddress.split(":")[0];
        int port = Integer.parseInt(httpHostAddress.split(":")[1]);

        properties.setUrl("http://" + httpHostAddress);
        // Keep integration tests deterministic with near-immediate visibility in search.
        properties.setIndexRefreshInterval(Duration.ofMillis(100));
        properties.setWaitForIndexRefresh(true);
        // Single-node test container: one shard and no replicas, and only wait for a yellow
        // cluster (green is fragile on a single node under indexing load). This minimizes the
        // cluster-state churn of creating/deleting indices on every test.
        properties.setIndexShardCount(1);
        properties.setIndexReplicasCount(0);
        properties.setClusterHealthColor("yellow");

        RestClientBuilder restClientBuilder = RestClient.builder(new HttpHost(host, port, "http"));
        restClient = restClientBuilder.build();

        indexDAO =
                new ElasticSearchRestDAOV8(
                        restClientBuilder, new RetryTemplate(), properties, objectMapper);
        indexDAO.setup();
    }

    @After
    public void tearDown() throws Exception {
        deleteAllIndices();

        if (restClient != null) {
            restClient.close();
        }
    }

    private void deleteAllIndices() throws IOException {
        // Ask for only the index-name column so there are no padded/aligned columns to misparse
        // (the default _cat/indices output pads the health column, which shifts positional splits).
        Response beforeResponse =
                restClient.performRequest(new Request("GET", "/_cat/indices?h=index"));

        Reader streamReader = new InputStreamReader(beforeResponse.getEntity().getContent());
        BufferedReader bufferedReader = new BufferedReader(streamReader);

        String line;
        while ((line = bufferedReader.readLine()) != null) {
            String index = line.trim();
            if (index.isEmpty()) {
                continue;
            }
            restClient.performRequest(new Request("DELETE", String.format("/%s", index)));
        }
    }
}
