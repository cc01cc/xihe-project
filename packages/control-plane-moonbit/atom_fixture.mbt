///|
pub(all) struct AtomFixtureSummary {
  contract : String
  version : Int32
  total_cases : Int32
  evaluated_cases : Int32
  canonical_cases : Int32
  action_atoms : Int32
  capability_atoms : Int32
  instance_only_atoms : Int32
  unknown_gate : String
}

///|
fn atom_fixture_string(value : @json.Json) -> String? {
  match value {
    @json.Json::String(text) => Some(text)
    _ => None
  }
}

///|
fn atom_fixture_array(value : @json.Json) -> Array[@json.Json] {
  match value {
    @json.Json::Array(items) => items
    _ => []
  }
}

///|
fn atom_fixture_object(value : @json.Json) -> Map[String, @json.Json]? {
  match value {
    @json.Json::Object(map) => Some(map)
    _ => None
  }
}

///|
fn atom_fixture_count_strings(value : @json.Json) -> Int32 {
  let mut count = 0
  for item in atom_fixture_array(value) {
    match atom_fixture_string(item) {
      Some(_) => count = count + 1
      None => ()
    }
  }
  count
}

///|
fn atom_fixture_gate_known(gate : String) -> Bool {
  gate == "evaluate" ||
  gate == "scope" ||
  gate == "capability" ||
  gate == "parse" ||
  gate == "grant-write" ||
  gate == "canonical"
}

///|
pub fn inspect_atom_fixture(fixture_text : String) -> AtomFixtureSummary? {
  let root = @json.parse(fixture_text, reject_duplicate_keys=true) catch {
    _ => return None
  }
  let map = match atom_fixture_object(root) {
    Some(value) => value
    None => return None
  }
  let contract = match
    atom_fixture_string(map.get_or_default("contract", @json.Json::string(""))) {
    Some(value) => value
    None => return None
  }
  let version = match map.get_or_default("version", @json.Json::null()) {
    @json.Json::Number(number, ..) => number.to_int()
    _ => return None
  }
  let cases = atom_fixture_array(
    map.get_or_default("cases", @json.Json::array([])),
  )
  let mut evaluated = 0
  let mut canonical = 0
  let mut unknown = ""
  for item in cases {
    let case = match atom_fixture_object(item) {
      Some(value) => value
      None => continue
    }
    let gate = atom_fixture_string(
      case.get_or_default("gate", @json.Json::string("")),
    ).unwrap_or("")
    if !atom_fixture_gate_known(gate) {
      unknown = gate
    }
    if gate == "canonical" {
      canonical = canonical + 1
    } else {
      evaluated = evaluated + 1
    }
  }
  Some({
    contract,
    version,
    total_cases: cases.length(),
    evaluated_cases: evaluated,
    canonical_cases: canonical,
    action_atoms: atom_fixture_count_strings(
      map.get_or_default("actionAtoms", @json.Json::array([])),
    ),
    capability_atoms: atom_fixture_count_strings(
      map.get_or_default("capabilityAtoms", @json.Json::array([])),
    ),
    instance_only_atoms: atom_fixture_count_strings(
      map.get_or_default("instanceOnlyActionAtoms", @json.Json::array([])),
    ),
    unknown_gate: unknown,
  })
}
