package eventconformance

import (
	"fmt"
	"testing"
)

func TestAutomationOutboxMatchesSharedDedupeFixture(t *testing.T) {
	bundle, err := Load(fixtureDir(t))
	if err != nil {
		t.Fatal(err)
	}
	for _, dedupeCase := range bundle.Manifest.DedupeCase {
		outbox := NewAutomationOutbox()
		seen := map[string]bool{}
		for index, delivery := range dedupeCase.Deliveries {
			enqueued, created := outbox.Enqueue(
				fmt.Sprintf("%s-%d", dedupeCase.ID, index),
				delivery.SubscriptionID,
				delivery.DedupeKey,
			)
			if !created || seen[enqueued.DeliveryID] {
				continue
			}
			seen[enqueued.DeliveryID] = true
			if _, ok := outbox.Claim(enqueued.DeliveryID); !ok {
				t.Fatalf("%s: enqueued delivery is not claimable", dedupeCase.ID)
			}
			if ok := outbox.Succeed(enqueued.DeliveryID, "result"); !ok {
				t.Fatalf("%s: leased delivery did not succeed", dedupeCase.ID)
			}
		}
		if outbox.SideEffects != dedupeCase.ExpectedSideEffects {
			t.Fatalf("%s: side effects = %d, want %d",
				dedupeCase.ID, outbox.SideEffects, dedupeCase.ExpectedSideEffects)
		}
	}
}

func TestAutomationOutboxDedupeUsesSubscriptionAndDedupeKey(t *testing.T) {
	outbox := NewAutomationOutbox()
	first, created := outbox.Enqueue("delivery-1", "subscription-1", "calendar:occ:600")
	if !created {
		t.Fatal("first enqueue must create a delivery")
	}
	replay, created := outbox.Enqueue("delivery-1-replay", "subscription-1", "calendar:occ:600")
	if created {
		t.Fatal("replayed enqueue created a second delivery")
	}
	if replay.DeliveryID != first.DeliveryID {
		t.Fatalf("replay delivery id = %q, want %q", replay.DeliveryID, first.DeliveryID)
	}

	otherSubscription, created := outbox.Enqueue("delivery-2", "subscription-2", "calendar:occ:600")
	if !created {
		t.Fatal("a different subscription must create a distinct side effect")
	}
	if otherSubscription.DeliveryID == first.DeliveryID {
		t.Fatal("different subscriptions shared one delivery")
	}
}

func TestAutomationOutboxSucceedsAtMostOncePerDelivery(t *testing.T) {
	outbox := NewAutomationOutbox()
	delivery, _ := outbox.Enqueue("delivery-1", "subscription-1", "calendar:occ:600")
	if _, ok := outbox.Claim(delivery.DeliveryID); !ok {
		t.Fatal("pending delivery must be claimable")
	}
	if ok := outbox.Succeed(delivery.DeliveryID, "notification-1"); !ok {
		t.Fatal("leased delivery must succeed")
	}
	if ok := outbox.Succeed(delivery.DeliveryID, "notification-1"); ok {
		t.Fatal("replayed success created a second side effect")
	}
	if _, ok := outbox.Claim(delivery.DeliveryID); ok {
		t.Fatal("succeeded delivery must not be claimable")
	}
	if outbox.SideEffects != 1 {
		t.Fatalf("side effects = %d, want 1", outbox.SideEffects)
	}
}

func TestAutomationOutboxRetriesWithExponentialBackoffThenDeadLetters(t *testing.T) {
	outbox := NewAutomationOutbox()
	delivery, _ := outbox.Enqueue("delivery-1", "subscription-1", "calendar:occ:600")
	var delays []int
	for attempt := 1; attempt <= AutomationMaxAttempts; attempt++ {
		if _, ok := outbox.Claim(delivery.DeliveryID); !ok {
			t.Fatalf("attempt %d could not claim delivery", attempt)
		}
		retryable := outbox.Fail(delivery.DeliveryID, "capacity")
		if attempt == AutomationMaxAttempts {
			if retryable {
				t.Fatal("the eighth failure must dead-letter, not retry")
			}
			break
		}
		if !retryable || delivery.Status != DeliveryPending {
			t.Fatalf("attempt %d status = %s, want pending", attempt, delivery.Status)
		}
		delays = append(delays, delivery.NextAttemptAt)
	}
	for index, seconds := range []int{2, 4, 8, 16, 32, 64, 128} {
		if delays[index] != seconds {
			t.Fatalf("backoff %d = %d, want %d", index, delays[index], seconds)
		}
	}
	if delivery.Status != DeliveryDeadLetter {
		t.Fatalf("final status = %s, want dead_letter", delivery.Status)
	}
	if delivery.Attempts != AutomationMaxAttempts {
		t.Fatalf("attempts = %d, want %d", delivery.Attempts, AutomationMaxAttempts)
	}
	if outbox.SideEffects != 0 {
		t.Fatalf("failed delivery produced %d side effects", outbox.SideEffects)
	}
	if _, ok := outbox.Claim(delivery.DeliveryID); ok {
		t.Fatal("dead-letter delivery must not be claimable")
	}
}

func TestAutomationOutboxCancelsPendingDelivery(t *testing.T) {
	outbox := NewAutomationOutbox()
	delivery, _ := outbox.Enqueue("delivery-1", "subscription-1", "calendar:occ:600")
	if ok := outbox.Cancel(delivery.DeliveryID); !ok {
		t.Fatal("pending delivery must be cancellable")
	}
	if _, ok := outbox.Claim(delivery.DeliveryID); ok {
		t.Fatal("cancelled delivery must not be claimable")
	}
	if ok := outbox.Cancel(delivery.DeliveryID); ok {
		t.Fatal("cancelled delivery must be cancellable only once")
	}
	if delivery.Status != DeliveryCancelled {
		t.Fatalf("status = %s, want cancelled", delivery.Status)
	}
}

func TestAutomationOutboxCancelDoesNotReopenTerminalDelivery(t *testing.T) {
	outbox := NewAutomationOutbox()
	delivery, _ := outbox.Enqueue("delivery-1", "subscription-1", "calendar:occ:600")
	if _, ok := outbox.Claim(delivery.DeliveryID); !ok {
		t.Fatal("pending delivery must be claimable")
	}
	if ok := outbox.Succeed(delivery.DeliveryID, "notification-1"); !ok {
		t.Fatal("leased delivery must succeed")
	}
	if ok := outbox.Cancel(delivery.DeliveryID); ok {
		t.Fatal("succeeded delivery must not be cancellable")
	}
	if delivery.Status != DeliverySucceeded {
		t.Fatalf("status = %s, want succeeded", delivery.Status)
	}
	if outbox.SideEffects != 1 {
		t.Fatalf("side effects = %d, want 1", outbox.SideEffects)
	}
}
