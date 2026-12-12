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
package com.netflix.conductor.core.config;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConductorPropertiesTest {

    private final ConductorProperties properties = new ConductorProperties();

    @Test
    void getAllOnlyReturnsConductorPrefixedProperties() {
        String conductorKey = "conductor.test.getall.plain";
        String jvmKey = "test.getall.not-conductor";
        System.setProperty(conductorKey, "visible");
        System.setProperty(jvmKey, "should-not-leak");
        try {
            Map<String, Object> all = properties.getAll();

            assertEquals("visible", all.get(conductorKey));
            assertFalse(
                    all.containsKey(jvmKey), "non-conductor system properties must not be exposed");
            assertFalse(
                    all.containsKey("sun.java.command"),
                    "JVM internals must not be exposed via getAll()");
        } finally {
            System.clearProperty(conductorKey);
            System.clearProperty(jvmKey);
        }
    }

    @Test
    void getAllMasksSensitiveConductorProperties() {
        String passwordKey = "conductor.test.getall.redis.password";
        String secretKey = "conductor.test.getall.api.secret";
        String tokenKey = "conductor.test.getall.auth.token";
        String credentialKey = "conductor.test.getall.db.credential";
        String apiKeyKey = "conductor.test.getall.service.key";
        String plainKey = "conductor.test.getall.db.type";
        System.setProperty(passwordKey, "hunter2");
        System.setProperty(secretKey, "s3cr3t");
        System.setProperty(tokenKey, "tok");
        System.setProperty(credentialKey, "cred");
        System.setProperty(apiKeyKey, "ak");
        System.setProperty(plainKey, "redis_standalone");
        try {
            Map<String, Object> all = properties.getAll();

            assertEquals(ConductorProperties.MASKED_VALUE, all.get(passwordKey));
            assertEquals(ConductorProperties.MASKED_VALUE, all.get(secretKey));
            assertEquals(ConductorProperties.MASKED_VALUE, all.get(tokenKey));
            assertEquals(ConductorProperties.MASKED_VALUE, all.get(credentialKey));
            assertEquals(ConductorProperties.MASKED_VALUE, all.get(apiKeyKey));
            // non-sensitive conductor properties pass through unmasked
            assertEquals("redis_standalone", all.get(plainKey));
            assertTrue(((String) all.get(passwordKey)).indexOf("hunter2") < 0);
        } finally {
            System.clearProperty(passwordKey);
            System.clearProperty(secretKey);
            System.clearProperty(tokenKey);
            System.clearProperty(credentialKey);
            System.clearProperty(apiKeyKey);
            System.clearProperty(plainKey);
        }
    }
}
