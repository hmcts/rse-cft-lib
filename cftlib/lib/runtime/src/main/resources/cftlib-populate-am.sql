
with entries(val) as (select jsonb_array_elements(?::jsonb))
, rows(actor_id, overrideAll, replaceOrganisationRoles, skipExisting, val) as (
  select val->>'id', val->>'overrideAll', val->>'replaceOrganisationRoles', val->>'skipExisting', jsonb_array_elements(val->'roleAssignments')
  from entries
), clean as (
  -- Optionally clean existing role assignments if requested: all of them, or only the organisational ones, as
  -- organisational role mapping replaces them, keeping the user's case roles.
  delete from role_assignment
  where actor_id in (select actor_id from rows where overrideAll::boolean = true)
     or (role_type = 'ORGANISATION'
         and actor_id in (select actor_id from rows where replaceOrganisationRoles::boolean = true))
), actors as (
insert into role_assignment
  select
    gen_random_uuid() as id,
    'IDAM' as actor_id_type,
    actor_id,
    r."roleType",
    r."roleName",
    r.classification,
    r."grantType",
    r."roleCategory",
    r."readOnly",
    now() at time zone 'utc' as begin_time,
    now() at time zone 'utc' + interval '10 years' as end_time,
    r.attributes,
    now() at time zone 'utc' as created,
    r.authorisations
  from rows,
    jsonb_to_record(val) as r(
      "roleType" text,
      "roleName" text,
      "grantType" text,
      "roleCategory" text,
      "classification" text,
      "readOnly" boolean,
      attributes jsonb,
      authorisations text[]
    )
  -- Optionally leave an assignment the actor already has, attributes included, so a user cftlib does not own keeps everything else.
  where not (coalesce(skipExisting::boolean, false) and exists (
    select 1 from role_assignment ra
    where ra.actor_id = rows.actor_id and ra.role_type = r."roleType" and ra.role_name = r."roleName"
      and ra.grant_type = r."grantType" and ra.attributes = r.attributes))
  returning actor_id
)
insert into actor_cache_control
  select distinct actor_id, 1, '{}'::jsonb  from actors
on conflict (actor_id) do update set etag = actor_cache_control.etag + 1
returning *
