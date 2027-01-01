-- V3: Fail-closed PostgreSQL Row-Level Security (FORCE ROW LEVEL SECURITY) and
-- least-privilege database roles (arx_auth_rw, arx_api_rw, arx_ingestion_rw).
-- All runtime roles are explicitly NOBYPASSRLS.

begin;

-- =============================================================================
-- 1. Enable and FORCE Row-Level Security on every tenant-owned table
-- =============================================================================

do $$
declare
    tbl record;
begin
    for tbl in
        select table_schema, table_name
        from information_schema.tables
        where table_schema in ('app', 'restricted')
          and table_type = 'BASE TABLE'
        order by table_schema, table_name
    loop
        execute format('alter table %I.%I enable row level security', tbl.table_schema, tbl.table_name);
        execute format('alter table %I.%I force row level security', tbl.table_schema, tbl.table_name);
        execute format('drop policy if exists tenant_isolation on %I.%I', tbl.table_schema, tbl.table_name);
        execute format(
            'create policy tenant_isolation on %I.%I '
            || 'using (tenant_id = control_plane.current_tenant_id()) '
            || 'with check (tenant_id = control_plane.current_tenant_id())',
            tbl.table_schema,
            tbl.table_name
        );
    end loop;
end
$$;

-- =============================================================================
-- 2. Least-privilege runtime roles (NOLOGIN group roles; bind login users/IAM roles to them)
-- =============================================================================

do $$
begin
    if not exists (select 1 from pg_roles where rolname = 'arx_auth_rw') then
        create role arx_auth_rw nologin nobypassrls;
    end if;
    if not exists (select 1 from pg_roles where rolname = 'arx_api_rw') then
        create role arx_api_rw nologin nobypassrls;
    end if;
    if not exists (select 1 from pg_roles where rolname = 'arx_ingestion_rw') then
        create role arx_ingestion_rw nologin nobypassrls;
    end if;
end
$$;

revoke all on schema public from public;
revoke all on schema control_plane from public;
revoke all on schema app from public;
revoke all on schema restricted from public;

-- Helper function execution for runtime roles
grant usage on schema control_plane to arx_auth_rw, arx_api_rw, arx_ingestion_rw;
grant execute on function control_plane.current_tenant_id() to arx_auth_rw, arx_api_rw, arx_ingestion_rw;

-- arx_auth_rw: authentication, RBAC lookup, user/role management, access audit
grant select, insert, update on control_plane.app_user, control_plane.user_role,
    control_plane.user_pharmacy_access to arx_auth_rw;
grant select on control_plane.tenant_registry, control_plane.role_definition,
    control_plane.permission_definition, control_plane.role_permission to arx_auth_rw;
grant select, insert on control_plane.permission_audit_event,
    control_plane.app_access_audit_event to arx_auth_rw;
grant usage, select on all sequences in schema control_plane to arx_auth_rw;

-- arx_api_rw: user-facing dashboards and safe operational APIs.
-- Explicitly has ZERO USAGE on schema "restricted" and NO access to app_user.password_hash.
grant select on control_plane.tenant_registry, control_plane.user_pharmacy_access,
    control_plane.role_definition, control_plane.permission_definition,
    control_plane.role_permission, control_plane.user_role to arx_api_rw;
grant insert on control_plane.app_access_audit_event to arx_api_rw;
grant usage, select on sequence control_plane.app_access_audit_event_id_seq to arx_api_rw;

grant usage on schema app to arx_api_rw;
grant select on app.pharmacy, app.patient, app.drug, app.payer,
    app.ingestion_event, app.pharmacy_event, app.event_payment,
    app.prescription_fill to arx_api_rw;
grant select, update on app.patient_identity_review to arx_api_rw;

-- arx_ingestion_rw: webhook processor Lambda and canonical ingestion writers.
-- Explicitly has NO access to control_plane.app_user, user_role, or role_permission.
grant select on control_plane.tenant_registry, control_plane.source_integration_config to arx_ingestion_rw;
grant insert on control_plane.app_access_audit_event to arx_ingestion_rw;
grant usage, select on sequence control_plane.app_access_audit_event_id_seq to arx_ingestion_rw;

grant usage on schema app to arx_ingestion_rw;
grant select, insert, update on all tables in schema app to arx_ingestion_rw;
grant usage, select on all sequences in schema app to arx_ingestion_rw;

grant usage on schema restricted to arx_ingestion_rw;
grant select, insert, update, delete on restricted.raw_payload_archive to arx_ingestion_rw;
grant select, insert, update on restricted.patient_source_reference,
    restricted.source_rx_reference to arx_ingestion_rw;
grant select, insert on restricted.patient_source_provenance to arx_ingestion_rw;
grant usage, select on all sequences in schema restricted to arx_ingestion_rw;

commit;
