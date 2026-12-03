///|
#derive(Eq, Debug)
pub(all) struct AtomCaseResult {
  id : String
  expected : String
  actual : String
  expected_code : String
  actual_code : String
}

///|
pub(all) struct AtomFixtures {
  action_atoms : Array[String]
  capability_atoms : Array[String]
  instance_only : Array[String]
}

///|
fn atom_eval_strings(value : @json.Json) -> Array[String] {
  let result : Array[String] = []
  for item in atom_fixture_array(value) {
    match atom_fixture_string(item) {
      Some(text) => result.push(text)
      None => ()
    }
  }
  result
}

///|
fn atom_eval_fixtures(fixture_text : String) -> AtomFixtures? {
  let root = @json.parse(fixture_text, reject_duplicate_keys=true) catch {
    _ => return None
  }
  let map = match atom_fixture_object(root) {
    Some(value) => value
    None => return None
  }
  let action_atoms = atom_eval_strings(
    map.get_or_default("actionAtoms", @json.Json::array([])),
  )
  if action_atoms.length() == 0 {
    return None
  }
  Some({
    action_atoms,
    capability_atoms: atom_eval_strings(
      map.get_or_default("capabilityAtoms", @json.Json::array([])),
    ),
    instance_only: atom_eval_strings(
      map.get_or_default("instanceOnlyActionAtoms", @json.Json::array([])),
    ),
  })
}

///|
fn atom_eval_contains(values : Array[String], value : String) -> Bool {
  let mut found = false
  for candidate in values {
    if candidate == value {
      found = true
    }
  }
  found
}

///|
fn atom_eval_canonical_action(
  value : String,
  fixtures : AtomFixtures,
) -> String? {
  let bare = match value.strip_prefix("action:") {
    Some(rest) => rest.to_owned()
    None => value
  }
  if atom_eval_contains(fixtures.action_atoms, bare) {
    Some("action:\{bare}")
  } else {
    None
  }
}

///|
fn atom_eval_resource(atom : Map[String, @json.Json]) -> String {
  match atom.get("resource") {
    Some(@json.Json::String(text)) => {
      let trimmed = text.trim().to_owned()
      if trimmed.length() == 0 {
        "*"
      } else {
        trimmed
      }
    }
    _ => "*"
  }
}

///|
fn atom_eval_fs_parts(value : String) -> (String, String)? {
  match value.strip_prefix("fs:") {
    Some(rest) =>
      match rest.to_owned().split_once("/") {
        Some((root, path)) => Some((root.to_owned(), path.to_owned()))
        None => Some((rest.to_owned(), ""))
      }
    None => None
  }
}

///|
fn atom_eval_glob(
  pattern : String,
  resource : String,
  structured : Bool,
) -> Bool {
  if pattern == "*" {
    return true
  }
  if pattern == "**" {
    return true
  }
  if pattern == resource {
    return true
  }
  if pattern.has_prefix("**/") {
    return atom_eval_glob(pattern[3:].to_owned(), resource, structured)
  }
  if pattern.has_suffix("/**") {
    let prefix = pattern[0:pattern.length() - 3].to_owned()
    return resource == prefix || resource.has_prefix("\{prefix}/")
  }
  if pattern.has_suffix("/*") {
    let prefix = pattern[0:pattern.length() - 2].to_owned()
    if !resource.has_prefix("\{prefix}/") {
      return false
    }
    let rest = resource[prefix.length() + 1:].to_owned()
    return structured == true && !rest.contains("/")
  }
  false
}

///|
fn atom_eval_resource_matches(
  pattern_value : String,
  resource_value : String,
  shape : String,
) -> Bool {
  let pattern = match pattern_value.trim().to_owned() {
    "" => "*"
    value => value
  }
  let resource = resource_value.trim().to_owned()
  if resource.has_prefix("mcp:") && !pattern.has_prefix("mcp:") {
    return false
  }
  if pattern.has_prefix("fs:") &&
    resource.has_prefix("fs:") &&
    !pattern.contains("*") {
    let matched = match
      (atom_eval_fs_parts(pattern), atom_eval_fs_parts(resource)) {
      (Some((pattern_root, pattern_path)), Some((resource_root, resource_path))) =>
        pattern_root == resource_root &&
        (
          pattern_path == "" ||
          resource_path == pattern_path ||
          resource_path.has_prefix("\{pattern_path}/")
        )
      _ => false
    }
    matched
  } else if pattern.has_prefix("credential:") &&
    resource.has_prefix("credential:") {
    pattern == "credential:*" || pattern == resource
  } else if pattern == "*" || pattern == resource {
    true
  } else if pattern.contains("*") {
    atom_eval_glob(pattern, resource, shape == "STRUCTURED" || shape == "")
  } else {
    false
  }
}

///|
fn atom_eval_case(
  case : Map[String, @json.Json],
  fixtures : AtomFixtures,
) -> (String, String) {
  let gate = match
    atom_fixture_string(case.get_or_default("gate", @json.Json::string(""))) {
    Some(value) => value
    None => return ("deny", "")
  }
  if gate == "evaluate" {
    let levels = atom_fixture_array(
      case.get_or_default("levels", @json.Json::array([])),
    )
    let request = match
      atom_fixture_object(case.get_or_default("request", @json.Json::null())) {
      Some(value) => value
      None => return ("deny", "")
    }
    let actions = atom_eval_strings(
      request.get_or_default("actionClasses", @json.Json::array([])),
    )
    let resources = atom_eval_strings(
      request.get_or_default("resources", @json.Json::array([])),
    )
    let shape = match
      atom_fixture_string(
        request.get_or_default("shape", @json.Json::string("")),
      ) {
      Some(value) => value
      None => ""
    }
    if actions.length() == 0 || resources.length() == 0 || levels.length() == 0 {
      return ("deny", "")
    }
    let canonical_actions : Array[String] = []
    for action in actions {
      match atom_eval_canonical_action(action, fixtures) {
        Some(value) => canonical_actions.push(value)
        None => return ("deny", "unknown-action-class")
      }
    }
    for action in canonical_actions {
      for resource in resources {
        for level_json in levels {
          let level = match atom_fixture_object(level_json) {
            Some(value) => value
            None => return ("deny", "")
          }
          let atoms = atom_fixture_array(
            level.get_or_default("atoms", @json.Json::array([])),
          )
          let mut hit = false
          for atom_json in atoms {
            let atom = match atom_fixture_object(atom_json) {
              Some(value) => value
              None => continue
            }
            let raw = match
              atom_fixture_string(
                atom.get_or_default("actionClass", @json.Json::string("")),
              ) {
              Some(value) => value
              None => ""
            }
            match atom_eval_canonical_action(raw, fixtures) {
              Some(candidate) =>
                if candidate == action &&
                  atom_eval_resource_matches(
                    atom_eval_resource(atom),
                    resource,
                    shape,
                  ) {
                  hit = true
                  break
                }
              None => ()
            }
          }
          if !hit {
            return ("deny", "")
          }
        }
      }
    }
    return ("allow", "")
  }
  if gate == "scope" {
    let name = match
      atom_fixture_string(case.get_or_default("atom", @json.Json::string(""))) {
      Some(value) => value
      None => ""
    }
    let scope = match
      atom_fixture_string(
        case.get_or_default("scopeType", @json.Json::string("")),
      ) {
      Some(value) => value
      None => ""
    }
    let capability = atom_eval_contains(fixtures.capability_atoms, name) ||
      atom_eval_contains(
        fixtures.capability_atoms,
        match name.strip_prefix("cap:") {
          Some(rest) => rest.to_owned()
          None => name
        },
      )
    if capability {
      return if scope == "instance" {
        ("allow", "")
      } else {
        ("deny", "ROLE_SCOPE_MISMATCH")
      }
    }
    match atom_eval_canonical_action(name, fixtures) {
      None => ("deny", "UNKNOWN_ACTION_CLASS")
      Some(canonical) => {
        let bare = match canonical.strip_prefix("action:") {
          Some(rest) => rest.to_owned()
          None => canonical
        }
        if atom_eval_contains(fixtures.instance_only, bare) &&
          scope != "instance" {
          ("deny", "ROLE_SCOPE_MISMATCH")
        } else {
          ("allow", "")
        }
      }
    }
  } else if gate == "capability" {
    let name = match
      atom_fixture_string(case.get_or_default("atom", @json.Json::string(""))) {
      Some(value) => value
      None => ""
    }
    let capability = name.has_prefix("cap:") ||
      atom_eval_contains(fixtures.capability_atoms, name)
    if capability {
      ("deny", "NON_ACTION_ATOM")
    } else {
      match atom_eval_canonical_action(name, fixtures) {
        Some(_) => ("allow", "")
        None => ("deny", "")
      }
    }
  } else if gate == "parse" {
    let atoms = atom_fixture_array(
      case.get_or_default("atoms", @json.Json::array([])),
    )
    for atom_json in atoms {
      let atom = match atom_fixture_object(atom_json) {
        Some(value) => value
        None => return ("deny", "")
      }
      let raw = match
        atom_fixture_string(
          atom.get_or_default("actionClass", @json.Json::string("")),
        ) {
        Some(value) => value
        None => ""
      }
      match atom_eval_canonical_action(raw, fixtures) {
        None => return ("deny", "")
        Some(canonical) =>
          if canonical.has_prefix("action:credential_") {
            let resource = atom_eval_resource(atom)
            let valid = resource == "credential:*" ||
              (resource.has_prefix("credential:") && resource.length() == 47)
            if !valid {
              return ("deny", "INVALID_CREDENTIAL_RESOURCE")
            }
          }
      }
    }
    ("allow", "")
  } else if gate == "grant-write" {
    let resource = match
      atom_fixture_string(
        case.get_or_default("resource", @json.Json::string("")),
      ) {
      Some(value) => value
      None => ""
    }
    let grantability = if resource.trim().to_owned() == "" {
      "UNKNOWN"
    } else if resource == "*" {
      "GRANTABLE"
    } else {
      let resource_namespace = match resource.split_once(":") {
        Some((value, _)) => value.to_owned()
        None => ""
      }
      match resource_namespace {
        "fs" | "credential" | "skill" | "mcp" => "GRANTABLE"
        "phys" | "agent-unit" => "EVALUATION_ONLY"
        "workspace" | "session" => "CONTEXT_RESERVED"
        _ => "UNKNOWN"
      }
    }
    let check = match
      atom_fixture_string(case.get_or_default("check", @json.Json::string(""))) {
      Some(value) => value
      None => ""
    }
    if check == "grantability" {
      if grantability == "GRANTABLE" {
        ("allow", "")
      } else {
        ("deny", "INVALID_GRANT_RESOURCE")
      }
    } else if check == "unknownNamespace" {
      if grantability == "UNKNOWN" {
        ("deny", "INVALID_GRANT_RESOURCE")
      } else {
        ("allow", "")
      }
    } else {
      ("deny", "")
    }
  } else {
    ("skip", "")
  }
}

///|
pub fn run_atom_fixture(fixture_text : String) -> Array[AtomCaseResult] {
  let fixtures = match atom_eval_fixtures(fixture_text) {
    Some(value) => value
    None => return []
  }
  let root = @json.parse(fixture_text, reject_duplicate_keys=true) catch {
    _ => return []
  }
  let cases = match atom_fixture_object(root) {
    Some(map) =>
      atom_fixture_array(map.get_or_default("cases", @json.Json::array([])))
    None => []
  }
  let results : Array[AtomCaseResult] = []
  for item in cases {
    let case = match atom_fixture_object(item) {
      Some(value) => value
      None => continue
    }
    let id = match
      atom_fixture_string(case.get_or_default("id", @json.Json::string(""))) {
      Some(value) => value
      None => ""
    }
    let expected = match
      atom_fixture_string(case.get_or_default("expect", @json.Json::string(""))) {
      Some(value) => value
      None => ""
    }
    let expected_code = match
      atom_fixture_string(
        case.get_or_default("problemCode", @json.Json::string("")),
      ) {
      Some(value) => value
      None =>
        match
          atom_fixture_string(
            case.get_or_default("diagnosticCode", @json.Json::string("")),
          ) {
          Some(value) => value
          None => ""
        }
    }
    let (actual, actual_code) = atom_eval_case(case, fixtures)
    results.push({ id, expected, actual, expected_code, actual_code, })
  }
  results
}

///|
pub fn atom_results_json(results : Array[AtomCaseResult]) -> String {
  let total = results.length()
  let pass = results
    .iter()
    .filter(fn(result) {
      result.expected == result.actual &&
      (result.expected_code == "" || result.expected_code == result.actual_code)
    })
    .count()
  let fail = total - pass
  let cases : Array[@json.Json] = []
  for result in results {
    let matched = result.expected == result.actual &&
      (result.expected_code == "" || result.expected_code == result.actual_code)
    cases.push({
      "id": @json.Json::string(result.id),
      "expected": @json.Json::string(result.expected),
      "actual": @json.Json::string(result.actual),
      "expectedCode": @json.Json::string(result.expected_code),
      "actualCode": @json.Json::string(result.actual_code),
      "status": @json.Json::string(if matched { "PASS" } else { "FAIL" }),
    })
  }
  let body : @json.Json = {
    "contract": @json.Json::string("auth-policy/atom-decisions"),
    "research": @json.Json::boolean(true),
    "total": @json.Json::number(total.to_double()),
    "pass": @json.Json::number(pass.to_double()),
    "fail": @json.Json::number(fail.to_double()),
    "cases": @json.Json::array(cases),
  }
  body.stringify()
}
