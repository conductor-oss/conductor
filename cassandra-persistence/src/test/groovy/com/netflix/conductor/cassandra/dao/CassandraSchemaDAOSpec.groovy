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
package com.netflix.conductor.cassandra.dao

import com.netflix.conductor.common.metadata.SchemaDef

import spock.lang.Subject

/**
 * The same behaviours the shared {@code SchemaDAOTest} contract asserts for the SQL-backed DAOs,
 * run against a real Cassandra container. {@link SchemaDef} compares by identity (its equals calls
 * {@code super.equals}), so assertions here read the fields rather than the whole object.
 */
class CassandraSchemaDAOSpec extends CassandraSpec {

    @Subject
    CassandraSchemaDAO schemaDAO

    def setup() {
        schemaDAO = new CassandraSchemaDAO(session, objectMapper, cassandraProperties, statements)
    }

    private static SchemaDef schema(String name, int version) {
        SchemaDef schemaDef = new SchemaDef()
        schemaDef.setName(name)
        schemaDef.setVersion(version)
        schemaDef.setType(SchemaDef.Type.JSON)
        schemaDef.setData([type: "object"])
        return schemaDef
    }

    def "a saved schema comes back by name and version"() {
        given:
        String name = "schema_1"

        when:
        schemaDAO.save(schema(name, 1))
        def found = schemaDAO.findByNameAndVersion(name, 1)

        then:
        found != null
        found.getName() == name
        found.getVersion() == 1
        found.getType() == SchemaDef.Type.JSON
        found.getData() == [type: "object"]

        and: 'a missing version is null'
        schemaDAO.findByNameAndVersion(name, 2) == null
    }

    def "a missing schema is null"() {
        expect:
        schemaDAO.findByNameAndVersion("nope", 1) == null
        schemaDAO.findLatestVersionByName("nope") == null
    }

    def "every schema type is stored"() {
        expect:
        SchemaDef.Type.values().every { type ->
            def typed = schema("type_${type}", 1)
            typed.setType(type)
            schemaDAO.save(typed)
            schemaDAO.findByNameAndVersion("type_${type}", 1).getType() == type
        }
    }

    def "externalRef round-trips unresolved"() {
        given:
        def withRef = schema("ext_ref", 1)
        withRef.setType(SchemaDef.Type.AVRO)
        withRef.setExternalRef("registry://ext_ref")
        withRef.setData(null)

        when:
        schemaDAO.save(withRef)

        then:
        schemaDAO.findByNameAndVersion("ext_ref", 1).getExternalRef() == "registry://ext_ref"
    }

    def "saving the same version overwrites in place"() {
        given:
        String name = "overwrite"
        schemaDAO.save(schema(name, 1))

        when:
        def corrected = schema(name, 1)
        corrected.setData([type: "array"])
        schemaDAO.save(corrected)

        then:
        schemaDAO.findByNameAndVersion(name, 1).getData() == [type: "array"]
        schemaDAO.findAllVersionsByName(name).size() == 1
    }

    def "latest is the highest version rather than the last written"() {
        given:
        String name = "latest"

        when:
        schemaDAO.save(schema(name, 1))
        schemaDAO.save(schema(name, 10))
        schemaDAO.save(schema(name, 2))

        then:
        schemaDAO.findLatestVersionByName(name).getVersion() == 10
    }

    def "getAll carries every version ordered by name then version"() {
        when:
        schemaDAO.save(schema("listing_b", 1))
        schemaDAO.save(schema("listing_a", 2))
        schemaDAO.save(schema("listing_a", 1))

        then:
        def listed = schemaDAO.getAll().findAll { it.getName().startsWith("listing_") }
        listed.collect { [it.getName(), it.getVersion()] } ==
                [["listing_a", 1], ["listing_a", 2], ["listing_b", 1]]
    }

    def "every version of a name comes back newest first"() {
        when:
        schemaDAO.save(schema("versions", 1))
        schemaDAO.save(schema("versions", 3))
        schemaDAO.save(schema("versions", 2))

        then:
        schemaDAO.findAllVersionsByName("versions").collect { it.getVersion() } == [3, 2, 1]

        and: 'a name with no versions returns an empty list, not null'
        schemaDAO.findAllVersionsByName("absent") == []
    }

    def "deleting one version leaves the rest"() {
        given:
        schemaDAO.save(schema("del_one", 1))
        schemaDAO.save(schema("del_one", 2))

        expect:
        schemaDAO.deleteByNameAndVersion("del_one", 1) == 1
        schemaDAO.findByNameAndVersion("del_one", 1) == null
        schemaDAO.findByNameAndVersion("del_one", 2) != null
        schemaDAO.findLatestVersionByName("del_one").getVersion() == 2
    }

    def "deleting by name removes every version"() {
        given:
        schemaDAO.save(schema("del_all", 1))
        schemaDAO.save(schema("del_all", 2))
        schemaDAO.save(schema("del_survivor", 1))

        expect:
        schemaDAO.deleteAllByName("del_all") == 2
        schemaDAO.findAllVersionsByName("del_all").isEmpty()
        schemaDAO.findLatestVersionByName("del_all") == null
        schemaDAO.findAllVersionsByName("del_survivor").size() == 1
    }

    def "deleting something absent removes nothing"() {
        expect:
        schemaDAO.deleteByNameAndVersion("ghost", 1) == 0
        schemaDAO.deleteAllByName("ghost") == 0
    }

    def "a null version is refused"() {
        when:
        schemaDAO.findByNameAndVersion("x", null)

        then:
        thrown(NullPointerException)

        when:
        schemaDAO.deleteByNameAndVersion("x", null)

        then:
        thrown(NullPointerException)
    }

    def "deleting many names removes every version of each"() {
        given:
        schemaDAO.save(schema("bulk_first", 1))
        schemaDAO.save(schema("bulk_first", 2))
        schemaDAO.save(schema("bulk_second", 1))
        schemaDAO.save(schema("bulk_survivor", 1))

        expect: 'an unknown name contributes 0'
        schemaDAO.deleteAllByNames(["bulk_first", "bulk_second", "bulk_unknown"]) == 3
        schemaDAO.findAllVersionsByName("bulk_first").isEmpty()
        schemaDAO.findAllVersionsByName("bulk_second").isEmpty()
        schemaDAO.findAllVersionsByName("bulk_survivor").size() == 1
    }

    def "deleting no names removes nothing"() {
        given:
        schemaDAO.save(schema("keep", 1))

        expect:
        schemaDAO.deleteAllByNames([]) == 0
        schemaDAO.deleteAllByNames(null) == 0
        schemaDAO.findAllVersionsByName("keep").size() == 1
    }

    def "shortened schemas carry name and version only"() {
        given:
        schemaDAO.save(schema("short", 1))
        schemaDAO.save(schema("short", 2))

        when:
        def shortened = schemaDAO.getAllShortenedSchemas().findAll { it.getName() == "short" }

        then:
        shortened.collect { it.getVersion() } == [1, 2]
        shortened.every { it.getType() == null && it.getData() == null && it.getExternalRef() == null }
    }
}
