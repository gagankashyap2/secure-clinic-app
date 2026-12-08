package io.github.gagankashyap2.clinic.database;

import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Stops startup when the application's database connection can do more than {@link RuntimeGrants}
 * allows: with an owner's or superuser's connection the audit log would not be append-only.
 */
@Component
@Lazy(false)
class RuntimeRoleCheck {

    private static final String USER_SCHEMAS = "n.nspname <> 'information_schema' and n.nspname not like 'pg\\_%'";

    private record Privilege(String schema, String table, String column, String privilege) {
    }

    RuntimeRoleCheck(JdbcClient sql) {
        refuse(sql, "it is a superuser or may create roles or databases, replicate or bypass row security",
                "select 1 from pg_roles where rolname in (current_user, session_user) "
                        + "and (rolsuper or rolcreaterole or rolcreatedb or rolreplication or rolbypassrls)");
        refuse(sql, "it is a member of another role",
                "select 1 from pg_auth_members m join pg_roles r on r.oid = m.member "
                        + "where r.rolname in (current_user, session_user)");
        refuse(sql, "it owns database objects",
                "select 1 from pg_roles r where r.rolname = current_user and ("
                        + "exists (select 1 from pg_database d where d.datname = current_database() "
                        + "and d.datdba = r.oid) "
                        + "or exists (select 1 from pg_namespace n where n.nspowner = r.oid and " + USER_SCHEMAS + ") "
                        + "or exists (select 1 from pg_class c join pg_namespace n on n.oid = c.relnamespace "
                        + "where c.relowner = r.oid and " + USER_SCHEMAS + ") "
                        + "or exists (select 1 from pg_proc p where p.proowner = r.oid))");
        refuse(sql, "it may create objects",
                "select 1 where has_database_privilege(current_database(), 'CREATE') "
                        + "or has_database_privilege(current_database(), 'TEMPORARY') "
                        + "or exists (select 1 from pg_namespace n where " + USER_SCHEMAS
                        + " and has_schema_privilege(n.oid, 'CREATE'))");
        refuse(sql, "it may use a sequence",
                "select 1 from pg_class c join pg_namespace n on n.oid = c.relnamespace where " + USER_SCHEMAS
                        + " and case when c.relkind = 'S' then has_sequence_privilege(c.oid, 'USAGE, SELECT, UPDATE') "
                        + "else false end");
        requireNoExcessTableRights(sql);
    }

    private static void requireNoExcessTableRights(JdbcClient sql) {
        // MAINTAIN exists from PostgreSQL 17.
        boolean maintain = sql.sql("select current_setting('server_version_num')::int >= 170000")
                .query(Boolean.class)
                .single();
        String relations = "from pg_class c join pg_namespace n on n.oid = c.relnamespace ";
        String tables = "where " + USER_SCHEMAS + " and c.relkind in ('r', 'p', 'v', 'm', 'f') ";
        List<Privilege> held = sql.sql(
                        "select n.nspname, c.relname, null as attname, p.privilege " + relations
                        + "cross join unnest(array['DELETE', 'TRUNCATE', 'TRIGGER'"
                        + (maintain ? ", 'MAINTAIN'" : "") + "]) as p(privilege) "
                        + tables + "and has_table_privilege(c.oid, p.privilege) "
                        // These four can also be granted on single columns.
                        + "union all select n.nspname, c.relname, a.attname, p.privilege " + relations
                        + "join pg_attribute a on a.attrelid = c.oid and a.attnum > 0 and not a.attisdropped "
                        + "cross join unnest(array['SELECT', 'INSERT', 'UPDATE', 'REFERENCES']) as p(privilege) "
                        + tables + "and has_column_privilege(c.oid, a.attnum, p.privilege)")
                .query((row, number) -> new Privilege(row.getString(1), row.getString(2), row.getString(3),
                        row.getString(4)))
                .list();
        if (!held.stream().allMatch(RuntimeRoleCheck::allowed)) {
            throw refused("it has wider table rights than the application needs");
        }
    }

    private static boolean allowed(Privilege held) {
        return held.schema().equals("public") && RuntimeGrants.TABLES.stream()
                .filter(table -> table.name().equals(held.table()))
                .anyMatch(table -> table.privileges().contains(held.privilege())
                        || held.privilege().equals("UPDATE") && table.updatableColumns().contains(held.column()));
    }

    private static void refuse(JdbcClient sql, String reason, String offending) {
        if (!sql.sql(offending).query().listOfRows().isEmpty()) {
            throw refused(reason);
        }
    }

    private static IllegalStateException refused(String reason) {
        return new IllegalStateException("The database connection must use the restricted runtime role, but "
                + reason + ". Run the migrate step and connect as " + RuntimeGrants.ROLE);
    }
}
