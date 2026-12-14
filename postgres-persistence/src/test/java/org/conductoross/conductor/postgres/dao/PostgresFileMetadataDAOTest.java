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
package org.conductoross.conductor.postgres.dao;

import org.conductoross.conductor.dao.FileMetadataDAO;
import org.conductoross.conductor.dao.file.FileMetadataDAOTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;

import com.netflix.conductor.common.config.TestObjectMapperConfiguration;
import com.netflix.conductor.postgres.config.PostgresConfiguration;

/** Runs the {@link FileMetadataDAO} contract against a real PostgreSQL container. */
@ContextConfiguration(
        classes = {
            TestObjectMapperConfiguration.class,
            PostgresConfiguration.class,
            FlywayAutoConfiguration.class
        })
@SpringBootTest(
        properties = {"spring.flyway.clean-disabled=true", "conductor.file-storage.enabled=true"})
public class PostgresFileMetadataDAOTest extends FileMetadataDAOTest {

    @Autowired private FileMetadataDAO fileMetadataDAO;

    @Autowired private Flyway flyway;

    /** Other tests in this module clean the database, so re-run the migrations first. */
    @BeforeEach
    public void migrate() {
        flyway.migrate();
    }

    @Override
    protected FileMetadataDAO getFileMetadataDAO() {
        return fileMetadataDAO;
    }
}
