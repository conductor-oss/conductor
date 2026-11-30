/*
 * Copyright 2024 Conductor Authors.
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
package com.netflix.conductor.common.config;

import org.junit.Test;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;

import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Guards the Jackson 2 -> 3 binding compatibility configured on the shared mappers. A DTO that
 * declares both a no-arg and an all-args constructor (the shape Lombok's
 * {@code @NoArgsConstructor}/{@code @AllArgsConstructor} produces) must be bound through the no-arg
 * constructor so a field initializer survives when the property is omitted, rather than being
 * replaced by the Java default the all-args constructor would pass.
 *
 * <p>The end-to-end binding difference only manifests when DTOs are compiled with {@code
 * -parameters} (so Jackson can see the all-args constructor as an implicit creator), which this
 * module is not. Rather than bend the build to force that, this asserts the effective mapper
 * configuration that produces the behaviour — the exact settings a regression would drop — on both
 * the standalone {@link ObjectMapperProvider} mapper and the Spring-managed mapper built via {@link
 * ObjectMapperBuilderConfiguration}.
 */
public class ObjectMapperProviderLegacyBindingTest {

    @Test
    public void providerMapperPrefersNoArgConstructorBinding() {
        assertLegacyBinding(new ObjectMapperProvider().getObjectMapper());
    }

    @Test
    public void springManagedMapperPrefersNoArgConstructorBinding() {
        JsonMapper.Builder builder = JsonMapper.builder();
        JsonMapperBuilderCustomizer customizer =
                new ObjectMapperBuilderConfiguration().conductorJsonMapperBuilderCustomizer();
        customizer.customize(builder);

        assertLegacyBinding(builder.build());
    }

    private static void assertLegacyBinding(ObjectMapper mapper) {
        DeserializationConfig config = mapper.deserializationConfig();

        // Prefer the no-arg constructor over an implicit all-args one, so field initializers
        // survive
        // for properties absent from the JSON (e.g. a version = 1 default would otherwise be 0).
        assertFalse(
                "implicit all-args constructor must not win over the no-arg constructor",
                config.getConstructorDetector().allowImplicitWithDefaultConstructor());
        // The no-arg path needs these to populate immutable / getter-only legacy models.
        assertTrue(config.isEnabled(MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS));
        assertTrue(config.isEnabled(MapperFeature.USE_GETTERS_AS_SETTERS));
    }
}
