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
package com.netflix.conductor.server.config;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Properties;

import org.junit.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.util.PropertyPlaceholderHelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * The LiteLLM env vars that ai/README.md documents as read automatically must be bound by the
 * {@code application.properties} that goes into the image, like every other provider's env vars.
 *
 * <p>Without a shipped mapping, a user who sets only {@code LITELLM_BASE_URL}/{@code
 * LITELLM_API_KEY} gets the code fallback {@code http://localhost:4000} from {@code
 * LiteLLMConfiguration.getBaseURL()} and no API key, so the configured proxy is never reached.
 */
public class ShippedLiteLLMPropertiesTest {

    private static final String BASE_URL_PROPERTY = "conductor.ai.litellm.base-url";

    private static final String API_KEY_PROPERTY = "conductor.ai.litellm.api-key";

    private static Properties shipped() throws IOException {
        try (InputStream in =
                ShippedLiteLLMPropertiesTest.class.getResourceAsStream("/application.properties")) {
            assertNotNull("server application.properties is not on the classpath", in);
            Properties properties = new Properties();
            properties.load(in);
            return properties;
        }
    }

    private static String shippedAndResolved(String property, Map<String, Object> envVars)
            throws IOException {
        String rawValue = shipped().getProperty(property);
        assertNotNull(
                property
                        + " is not mapped in server application.properties; the documented env var "
                        + "is ignored",
                rawValue);
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources()
                .replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(
                                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                envVars));
        PropertyPlaceholderHelper helper =
                new PropertyPlaceholderHelper("${", "}", ":", null, true);
        return helper.replacePlaceholders(rawValue, env::getProperty);
    }

    @Test
    public void shippedServerBindsLITELLM_BASE_URLToTheLiteLLMBaseUrl() throws IOException {
        assertEquals(
                "http://litellm-proxy:4000",
                shippedAndResolved(
                        BASE_URL_PROPERTY,
                        Map.of("LITELLM_BASE_URL", "http://litellm-proxy:4000")));
    }

    @Test
    public void shippedServerKeepsTheCodeDefaultBaseUrlWithoutLITELLM_BASE_URL()
            throws IOException {
        assertEquals("http://localhost:4000", shippedAndResolved(BASE_URL_PROPERTY, Map.of()));
    }

    @Test
    public void shippedServerBindsLITELLM_API_KEYToTheLiteLLMApiKey() throws IOException {
        assertEquals(
                "sk-litellm-master-key",
                shippedAndResolved(
                        API_KEY_PROPERTY, Map.of("LITELLM_API_KEY", "sk-litellm-master-key")));
    }

    @Test
    public void shippedServerUsesAnEmptyApiKeyWithoutLITELLM_API_KEY() throws IOException {
        assertEquals("", shippedAndResolved(API_KEY_PROPERTY, Map.of()));
    }
}
