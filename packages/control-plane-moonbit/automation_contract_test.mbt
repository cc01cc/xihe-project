///|
fn automation_case_status(
  results : Array[@app.AutomationCaseResult],
  id : String,
) -> String? {
  for result in results {
    if result.id == id {
      return Some(result.status)
    }
  }
  None
}

///|
async test "shared event automation contract has explicit statuses" {
  let manifest = @fs.read_file("../../spec/events/fixtures/manifest.json").text()
  let results = @app.run_automation_contract(manifest).unwrap()
  assert_eq(results.length(), 9)
  let mut pass = 0
  let mut skip = 0
  let mut fail = 0
  for result in results {
    if result.status == "PASS" {
      pass += 1
    } else if result.status == "SKIP" {
      skip += 1
    } else {
      fail += 1
    }
  }
  assert_eq(pass, 7)
  assert_eq(skip, 2)
  assert_eq(fail, 0)
  for
    id in [
      "automation.dedupe.same-subscription-same-dedupe-key", "automation.dedupe.different-subscription-same-dedupe-key",
      "automation.dedupe.different-calendar-offset", "automation.retry.backoff",
      "automation.retry.dead-letter", "automation.cancel.pending", "automation.cancel.terminal",
    ] {
    assert_eq(automation_case_status(results, id), Some("PASS"))
  }
  assert_eq(
    automation_case_status(results, "automation.runtime.postgres"),
    Some("SKIP"),
  )
  assert_eq(
    automation_case_status(results, "automation.runtime.concurrent-workers"),
    Some("SKIP"),
  )
}

///|
test "automation dedupe does not collapse different subscriptions" {
  let outbox = @app.new_automation_outbox()
  let first = @app.enqueue_automation_delivery(
    outbox, "delivery-1", "subscription-1", "calendar:occ:600",
  ).unwrap()
  let replay = @app.enqueue_automation_delivery(
    outbox, "delivery-2", "subscription-1", "calendar:occ:600",
  ).unwrap()
  let other = @app.enqueue_automation_delivery(
    outbox, "delivery-3", "subscription-2", "calendar:occ:600",
  ).unwrap()
  assert_true(first.1)
  assert_true(!replay.1)
  assert_eq(first.0.id, replay.0.id)
  assert_true(other.1)
}

///|
test "automation retry and cancellation are explicit" {
  let outbox = @app.new_automation_outbox()
  let delivery = @app.enqueue_automation_delivery(
      outbox, "delivery-1", "subscription-1", "calendar:occ:600",
    ).unwrap().0
  assert_true(@app.claim_automation_delivery(outbox, delivery.id))
  assert_true(@app.fail_automation_delivery(outbox, delivery.id, "transient"))
  let pending = outbox.deliveries.get(delivery.id).unwrap()
  assert_eq(@app.automation_status_name(pending.status), "pending")
  assert_eq(pending.attempts, 1)
  assert_eq(pending.next_attempt_at_sec, 2)
  assert_true(@app.cancel_automation_delivery(outbox, delivery.id))
  assert_true(!@app.claim_automation_delivery(outbox, delivery.id))
  let cancelled = outbox.deliveries.get(delivery.id).unwrap()
  assert_eq(@app.automation_status_name(cancelled.status), "cancelled")
}

///|
test "automation contract rejects malformed fixture identity" {
  match @app.run_automation_contract("{\"contract\":\"other\",\"version\":1}") {
    None => ()
    Some(_) => abort("wrong contract name was accepted")
  }
  match
    @app.run_automation_contract(
      "{\"contract\":\"event-catalog\",\"contract\":\"event-catalog\",\"version\":1}",
    ) {
    None => ()
    Some(_) => abort("duplicate JSON key was accepted")
  }
  match
    @app.run_automation_contract(
      "{\"contract\":\"event-catalog\",\"version\":1}",
    ) {
    None => ()
    Some(_) => abort("missing dedupeCases was accepted")
  }
}
