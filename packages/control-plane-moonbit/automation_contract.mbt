///|
#derive(Eq, Debug)
pub(all) enum AutomationDeliveryStatus {
  Pending
  Leased
  Succeeded
  DeadLetter
  Cancelled
}

///|
pub(all) struct AutomationDelivery {
  id : String
  status : AutomationDeliveryStatus
  attempts : Int32
  next_attempt_at_sec : Int32
  last_error : String
  result_ref : String
}

///|
pub(all) struct AutomationOutbox {
  deliveries : Map[String, AutomationDelivery]
  by_key : Map[String, String]
}

///|
pub(all) struct AutomationCaseResult {
  id : String
  category : String
  expected : String
  actual : String
  status : String
  detail : String
}

///|
pub fn new_automation_outbox() -> AutomationOutbox {
  { deliveries: Map([]), by_key: Map([]), }
}

///|
pub fn automation_status_name(status : AutomationDeliveryStatus) -> String {
  match status {
    Pending => "pending"
    Leased => "leased"
    Succeeded => "succeeded"
    DeadLetter => "dead_letter"
    Cancelled => "cancelled"
  }
}

///|
fn automation_dedupe_key(
  subscription_id : String,
  dedupe_key : String,
) -> String {
  "\{subscription_id.length()}:\{subscription_id}:\{dedupe_key}"
}

///|
pub fn enqueue_automation_delivery(
  outbox : AutomationOutbox,
  delivery_id : String,
  subscription_id : String,
  dedupe_key : String,
) -> (AutomationDelivery, Bool)? {
  let key = automation_dedupe_key(subscription_id, dedupe_key)
  match outbox.by_key.get(key) {
    Some(existing_id) =>
      match outbox.deliveries.get(existing_id) {
        Some(delivery) => Some((delivery, false))
        None => None
      }
    None => {
      let delivery = {
        id: delivery_id,
        status: Pending,
        attempts: 0,
        next_attempt_at_sec: 0,
        last_error: "",
        result_ref: "",
      }
      let deliveries = outbox.deliveries
      deliveries[delivery_id] = delivery
      outbox.by_key[key] = delivery_id
      Some((delivery, true))
    }
  }
}

///|
pub fn claim_automation_delivery(
  outbox : AutomationOutbox,
  delivery_id : String,
) -> Bool {
  match outbox.deliveries.get(delivery_id) {
    Some(delivery) if delivery.status == Pending => {
      let deliveries = outbox.deliveries
      deliveries[delivery_id] = {
        id: delivery.id,
        status: Leased,
        attempts: delivery.attempts,
        next_attempt_at_sec: delivery.next_attempt_at_sec,
        last_error: delivery.last_error,
        result_ref: delivery.result_ref,
      }
      true
    }
    _ => false
  }
}

///|
pub fn succeed_automation_delivery(
  outbox : AutomationOutbox,
  delivery_id : String,
  result_ref : String,
) -> Bool {
  match outbox.deliveries.get(delivery_id) {
    Some(delivery) if delivery.status == Leased => {
      let deliveries = outbox.deliveries
      deliveries[delivery_id] = {
        id: delivery.id,
        status: Succeeded,
        attempts: delivery.attempts,
        next_attempt_at_sec: 0,
        last_error: "",
        result_ref,
      }
      true
    }
    _ => false
  }
}

///|
pub fn automation_backoff_seconds(attempt : Int32) -> Int32 {
  if attempt <= 0 {
    return 0
  }
  let mut delay = 2
  let mut index = 1
  while index < attempt {
    delay = delay * 2
    if delay >= 300 {
      return 300
    }
    index += 1
  }
  delay
}

///|
pub fn fail_automation_delivery(
  outbox : AutomationOutbox,
  delivery_id : String,
  cause : String,
) -> Bool {
  match outbox.deliveries.get(delivery_id) {
    Some(delivery) if delivery.status == Leased => {
      let attempts = delivery.attempts + 1
      let deliveries = outbox.deliveries
      if attempts >= 8 {
        deliveries[delivery_id] = {
          id: delivery.id,
          status: DeadLetter,
          attempts,
          next_attempt_at_sec: 0,
          last_error: cause,
          result_ref: "",
        }
        false
      } else {
        deliveries[delivery_id] = {
          id: delivery.id,
          status: Pending,
          attempts,
          next_attempt_at_sec: automation_backoff_seconds(attempts),
          last_error: cause,
          result_ref: "",
        }
        true
      }
    }
    _ => false
  }
}

///|
pub fn cancel_automation_delivery(
  outbox : AutomationOutbox,
  delivery_id : String,
) -> Bool {
  match outbox.deliveries.get(delivery_id) {
    Some(delivery) if delivery.status == Pending || delivery.status == Leased => {
      let deliveries = outbox.deliveries
      deliveries[delivery_id] = {
        id: delivery.id,
        status: Cancelled,
        attempts: delivery.attempts,
        next_attempt_at_sec: 0,
        last_error: delivery.last_error,
        result_ref: delivery.result_ref,
      }
      true
    }
    _ => false
  }
}

///|
pub fn automation_side_effects(outbox : AutomationOutbox) -> Int32 {
  let mut count = 0
  for pair in outbox.deliveries {
    let (_, delivery) = pair
    if delivery.status == Succeeded {
      count += 1
    }
  }
  count
}

///|
fn automation_case(
  id : String,
  category : String,
  expected : String,
  actual : String,
  pass : Bool,
  detail : String,
) -> AutomationCaseResult {
  {
    id,
    category,
    expected,
    actual,
    status: if pass {
      "PASS"
    } else {
      "FAIL"
    },
    detail,
  }
}

///|
fn automation_skip(
  id : String,
  category : String,
  detail : String,
) -> AutomationCaseResult {
  {
    id,
    category,
    expected: "not implemented in the MoonBit research slice",
    actual: "skip",
    status: "SKIP",
    detail,
  }
}

///|
fn automation_json_object(value : @json.Json) -> Map[String, @json.Json]? {
  match value {
    @json.Json::Object(map) => Some(map)
    _ => None
  }
}

///|
fn automation_json_array(value : @json.Json) -> Array[@json.Json] {
  match value {
    @json.Json::Array(items) => items
    _ => []
  }
}

///|
fn automation_json_string(value : @json.Json) -> String? {
  match value {
    @json.Json::String(text) => Some(text)
    _ => None
  }
}

///|
fn automation_json_int(value : @json.Json) -> Int32? {
  match value {
    @json.Json::Number(number, ..) => Some(number.to_int())
    _ => None
  }
}

///|
fn automation_ints_csv(values : Array[Int32]) -> String {
  let mut text = ""
  for index, value in values {
    if index > 0 {
      text = "\{text},"
    }
    text = "\{text}\{value}"
  }
  text
}

///|
fn automation_retry_backoff_case() -> AutomationCaseResult {
  let delays : Array[Int32] = []
  for attempt in 1..<=9 {
    delays.push(automation_backoff_seconds(attempt))
  }
  let actual = automation_ints_csv(delays)
  let expected = "2,4,8,16,32,64,128,256,300"
  automation_case(
    "automation.retry.backoff",
    "retry",
    expected,
    actual,
    actual == expected,
    "attempt 1 starts at 2s; the exponential delay is capped at 300s",
  )
}

///|
fn automation_retry_dead_letter_case() -> AutomationCaseResult {
  let outbox = new_automation_outbox()
  let delivery = enqueue_automation_delivery(
      outbox, "retry-delivery", "retry-subscription", "workspace_task:retry",
    ).unwrap().0
  for _ in 0..<8 {
    let _ = claim_automation_delivery(outbox, delivery.id)
    let _ = fail_automation_delivery(outbox, delivery.id, "transient")
  }
  let terminal = outbox.deliveries.get(delivery.id).unwrap()
  let claimable = claim_automation_delivery(outbox, delivery.id)
  let actual = "\{automation_status_name(terminal.status)}:attempts=\{terminal.attempts}:claimable=\{claimable}"
  let expected = "dead_letter:attempts=8:claimable=false"
  automation_case(
    "automation.retry.dead-letter",
    "retry",
    expected,
    actual,
    actual == expected,
    "the eighth failure is terminal and does not become claimable again",
  )
}

///|
fn automation_cancel_pending_case() -> AutomationCaseResult {
  let outbox = new_automation_outbox()
  let delivery = enqueue_automation_delivery(
      outbox, "cancel-delivery", "cancel-subscription", "workspace_task:cancel",
    ).unwrap().0
  let cancelled = cancel_automation_delivery(outbox, delivery.id)
  let claimable = claim_automation_delivery(outbox, delivery.id)
  let cancelled_again = cancel_automation_delivery(outbox, delivery.id)
  let terminal = outbox.deliveries.get(delivery.id).unwrap()
  let actual = "\{automation_status_name(terminal.status)}:claimable=\{claimable}:recancel=\{cancelled_again}"
  let expected = "cancelled:claimable=false:recancel=false"
  automation_case(
    "automation.cancel.pending",
    "cancel",
    expected,
    actual,
    cancelled && actual == expected,
    "a pending delivery is cancelled once and never becomes claimable again",
  )
}

///|
fn automation_cancel_terminal_case() -> AutomationCaseResult {
  let outbox = new_automation_outbox()
  let delivery = enqueue_automation_delivery(
      outbox, "terminal-delivery", "terminal-subscription", "workspace_task:terminal",
    ).unwrap().0
  let _ = claim_automation_delivery(outbox, delivery.id)
  let _ = succeed_automation_delivery(
    outbox,
    delivery.id,
    "notification:terminal",
  )
  let cancelled = cancel_automation_delivery(outbox, delivery.id)
  let actual = "sideEffects=\{automation_side_effects(outbox)}:recancel=\{cancelled}"
  let expected = "sideEffects=1:recancel=false"
  automation_case(
    "automation.cancel.terminal",
    "cancel",
    expected,
    actual,
    actual == expected,
    "a succeeded delivery keeps one side effect and cannot be cancelled",
  )
}

///|
pub fn run_automation_contract(
  manifest_text : String,
) -> Array[AutomationCaseResult]? {
  let root = @json.parse(manifest_text, reject_duplicate_keys=true) catch {
    _ => return None
  }
  let manifest = match automation_json_object(root) {
    Some(value) => value
    None => return None
  }
  let contract = automation_json_string(
    manifest.get_or_default("contract", @json.Json::string("")),
  ).unwrap_or("")
  if contract != "event-catalog" {
    return None
  }
  let version = automation_json_int(
    manifest.get_or_default("version", @json.Json::null()),
  )
  if version != Some(1) {
    return None
  }
  let dedupe_cases = automation_json_array(
    manifest.get_or_default("dedupeCases", @json.Json::array([])),
  )
  if dedupe_cases.length() != 3 {
    return None
  }
  let results : Array[AutomationCaseResult] = []
  for case_json in dedupe_cases {
    let dedupe_case = match automation_json_object(case_json) {
      Some(value) => value
      None => return None
    }
    let case_id = automation_json_string(
      dedupe_case.get_or_default("id", @json.Json::string("")),
    ).unwrap_or("")
    let deliveries = automation_json_array(
      dedupe_case.get_or_default("deliveries", @json.Json::array([])),
    )
    if case_id == "" || deliveries.length() != 2 {
      return None
    }
    let expected = match
      automation_json_int(
        dedupe_case.get_or_default("expectedSideEffects", @json.Json::null()),
      ) {
      Some(value) => value
      None => return None
    }
    let outbox = new_automation_outbox()
    for delivery_json in deliveries {
      let delivery = match automation_json_object(delivery_json) {
        Some(value) => value
        None => return None
      }
      let subscription_id = automation_json_string(
        delivery.get_or_default("subscriptionId", @json.Json::string("")),
      ).unwrap_or("")
      let dedupe_key = automation_json_string(
        delivery.get_or_default("dedupeKey", @json.Json::string("")),
      ).unwrap_or("")
      let entry_id = "\{case_id}:\{outbox.deliveries.length()}"
      let enqueue = enqueue_automation_delivery(
        outbox, entry_id, subscription_id, dedupe_key,
      )
      let (enqueued, created) = match enqueue {
        Some(value) => value
        None => return None
      }
      if created {
        let _ = claim_automation_delivery(outbox, enqueued.id)
        let _ = succeed_automation_delivery(outbox, enqueued.id, "result")
      }
    }
    let actual = automation_side_effects(outbox)
    results.push(
      automation_case(
        "automation.dedupe.\{case_id}",
        "dedupe",
        "sideEffects=\{expected}",
        "sideEffects=\{actual}",
        actual == expected,
        "delivery identity is (dedupeKey, subscriptionId)",
      ),
    )
  }
  results.push(automation_retry_backoff_case())
  results.push(automation_retry_dead_letter_case())
  results.push(automation_cancel_pending_case())
  results.push(automation_cancel_terminal_case())
  results.push(
    automation_skip(
      "automation.runtime.postgres", "runtime", "MoonBit research slice has no PostgreSQL outbox or worker; database runtime parity is not claimed",
    ),
  )
  results.push(
    automation_skip(
      "automation.runtime.concurrent-workers", "runtime", "MoonBit research slice has no concurrent worker loop; its parity with Go/Java is not verified",
    ),
  )
  Some(results)
}

///|
pub fn automation_fixture_failure(
  detail : String,
) -> Array[AutomationCaseResult] {
  [
    automation_case(
      "automation.fixture.load", "fixture", "strict event-catalog manifest version 1",
      "invalid fixture", false, detail,
    ),
  ]
}

///|
pub fn automation_results_json(results : Array[AutomationCaseResult]) -> String {
  let mut pass = 0
  let mut skip = 0
  let mut fail = 0
  let cases : Array[@json.Json] = []
  for result in results {
    if result.status == "PASS" {
      pass += 1
    } else if result.status == "SKIP" {
      skip += 1
    } else {
      fail += 1
    }
    cases.push({
      "id": @json.Json::string(result.id),
      "category": @json.Json::string(result.category),
      "expected": @json.Json::string(result.expected),
      "actual": @json.Json::string(result.actual),
      "status": @json.Json::string(result.status),
      "detail": @json.Json::string(result.detail),
    })
  }
  let body : @json.Json = {
    "contract": @json.Json::string("event-catalog/automation"),
    "version": @json.Json::number(1),
    "research": @json.Json::boolean(true),
    "implementation": @json.Json::string("moonbit"),
    "total": @json.Json::number(results.length().to_double()),
    "pass": @json.Json::number(pass.to_double()),
    "skip": @json.Json::number(skip.to_double()),
    "fail": @json.Json::number(fail.to_double()),
    "cases": @json.Json::array(cases),
  }
  body.stringify()
}
