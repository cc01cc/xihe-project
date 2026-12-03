///|
fn env_or(name : String, fallback : String) -> String {
  match @env.get_env_var(name) {
    Some(value) if value != "" => value
    _ => fallback
  }
}

///|
fn env_int(name : String, fallback : Int32) -> Int32 {
  match @env.get_env_var(name) {
    Some(value) => @string.parse_int(value) catch { _ => fallback }
    _ => fallback
  }
}

///|
async fn scalar_int(client : @client.Client, sql : String) -> Int64 {
  let value : Int64 = client.query_one(sql).get_name("value")
  value
}

///|
async fn scalar_text(client : @client.Client, sql : String) -> String {
  let value : String = client.query_one(sql).get_name("value")
  value
}

///|
async fn probe(client : @client.Client) -> Unit {
  client.batch_execute(
    "drop table if exists probe_embedding; drop table if exists probe_workspace; drop table if exists probe_tx; drop role if exists cp_probe_app;",
  )
  client.batch_execute(
    "create table probe_tx (id int primary key, note text not null);",
  )
  let committed_tx = client.transaction()
  committed_tx.batch_execute("insert into probe_tx values (1, 'commit');")
  committed_tx.commit()
  let committed = scalar_int(
    client, "select count(*)::bigint as value from probe_tx where id = 1",
  )
  let rolled_back_tx = client.transaction()
  rolled_back_tx.batch_execute("insert into probe_tx values (2, 'rollback');")
  rolled_back_tx.rollback()
  let rolled_back = scalar_int(
    client, "select count(*)::bigint as value from probe_tx where id = 2",
  )

  client.batch_execute(
    "create table probe_workspace (id int primary key, workspace_id text not null, body text not null);",
  )
  client.batch_execute(
    "insert into probe_workspace values (1, 'workspace-a', 'alpha'), (2, 'workspace-b', 'beta');",
  )
  client.batch_execute("alter table probe_workspace enable row level security;")
  client.batch_execute("alter table probe_workspace force row level security;")
  client.batch_execute(
    "create policy cp_workspace_isolation on probe_workspace using (workspace_id = current_setting('app.workspace_id', true)) with check (workspace_id = current_setting('app.workspace_id', true));",
  )
  client.batch_execute("create role cp_probe_app nologin;")
  client.batch_execute(
    "grant select, insert, update, delete on probe_workspace to cp_probe_app;",
  )
  client.batch_execute("set role cp_probe_app;")
  client.batch_execute(
    "select set_config('app.workspace_id', 'workspace-a', false);",
  )
  let visible_a = scalar_int(
    client, "select count(*)::bigint as value from probe_workspace",
  )
  let denied_cross_workspace = try {
    client.batch_execute(
      "insert into probe_workspace values (99, 'workspace-b', 'forbidden');",
    )
    false
  } catch {
    _ => true
  }
  client.batch_execute(
    "select set_config('app.workspace_id', 'workspace-b', false);",
  )
  let visible_b = scalar_int(
    client, "select count(*)::bigint as value from probe_workspace",
  )
  client.batch_execute("reset role;")

  client.batch_execute("create extension if not exists vector;")
  client.batch_execute(
    "create table probe_embedding (id text primary key, embedding vector(768) not null);",
  )
  client.batch_execute(
    "create index probe_embedding_l2 on probe_embedding using hnsw (embedding vector_l2_ops);",
  )
  client.batch_execute(
    "insert into probe_embedding values ('zero', ('[' || array_to_string(array_fill(0.0::real, array[768]), ',') || ']')::vector), ('one', ('[' || array_to_string(array_fill(1.0::real, array[768]), ',') || ']')::vector);",
  )
  client.batch_execute(
    "insert into probe_embedding values ('one', ('[' || array_to_string(array_fill(1.0::real, array[768]), ',') || ']')::vector) on conflict (id) do update set embedding = excluded.embedding;",
  )
  let vector_count = scalar_int(
    client, "select count(*)::bigint as value from probe_embedding",
  )
  let vector_dims = scalar_int(
    client, "select vector_dims(embedding)::bigint as value from probe_embedding where id = 'one'",
  )
  let hnsw_index = scalar_int(
    client, "select count(*)::bigint as value from pg_indexes where indexname = 'probe_embedding_l2'",
  )
  let nearest = scalar_text(
    client, "select id as value from probe_embedding order by embedding <-> ('[' || array_to_string(array_fill(1.0::real, array[768]), ',') || ']')::vector limit 1",
  )
  println(
    "PG_PROBE_OK commit=\{committed} rollback=\{rolled_back} visible_a=\{visible_a} visible_b=\{visible_b} cross_denied=\{denied_cross_workspace} vectors=\{vector_count} dims=\{vector_dims} hnsw_index=\{hnsw_index} nearest=\{nearest}",
  )
}

///|
async fn main {
  let host = env_or("PGHOST", "127.0.0.1")
  let port = env_int("PGPORT", 55432)
  let user = env_or("PGUSER", "postgres")
  let database = env_or("PGDATABASE", "postgres")
  let password = env_or("PGPASSWORD", "")
  @async.with_task_group(group => {
    let config = @client.Config::Config(
      host,
      port~,
      user~,
      database~,
      password~,
      ssl_mode=@client.SslMode::Disable,
      application_name="xh-moonbit-pg-probe",
    )
    let (client, executor) = @client.Client::create(config)
    defer client.close()
    let task = group.spawn(no_wait=true, () => executor.run())
    client.ready()
    probe(client)
    client.shutdown()
    task.wait()
  })
}
