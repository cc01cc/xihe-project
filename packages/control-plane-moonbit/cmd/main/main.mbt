///|
fn env_or(name : String, fallback : String) -> String {
  match @env.get_env_var(name) {
    Some(value) if value != "" => value
    _ => fallback
  }
}

///|
async fn main {
  let token = match @env.get_env_var("XH_MOON_CP_RESEARCH_TOKEN") {
    Some(value) if value != "" => value
    _ => {
      println("XH_MOON_CP_RESEARCH_TOKEN is required")
      @env.exit(2)
    }
  }
  let commit = match @env.get_env_var("XH_MOON_CP_COMMIT") {
    Some(value) if value != "" => Some(value)
    _ => None
  }
  let config = @app.Config::new(
    token,
    commit,
    env_or("XH_MOON_CP_VERSION", "0.1.0-research"),
    env_or("XH_MOON_CP_STACK_ID", "stack-8"),
    env_or("XH_MOON_CP_RELEASE_CHANNEL", "dev"),
    @app.format_iso8601(@env.now()),
  )
  let address = env_or("XH_MOON_CP_ADDR", "127.0.0.1:18081")
  let max_requests = @app.parse_non_negative_int(
    env_or("XH_MOON_CP_MAX_REQUESTS", "0"),
    0,
  )
  println("MoonBit CP research server listening on \{address}")
  @app.serve(config, address, max_requests) catch {
    error => {
      println("server failed: \{error}")
      @env.exit(2)
    }
  }
}
