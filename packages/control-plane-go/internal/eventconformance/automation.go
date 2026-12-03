package eventconformance

// This file is an executable reference model for spec/events §9. It is not a
// production queue or outbox: it has no database, worker, clock or goroutine.
// Its only purpose is to freeze the dedupe/retry/dead-letter semantics that a
// future CP implementation must preserve.

const (
	AutomationMaxAttempts = 8
	AutomationBaseDelay   = 2
	AutomationMaxDelay    = 300
)

type DeliveryState string

const (
	DeliveryPending    DeliveryState = "pending"
	DeliveryLeased     DeliveryState = "leased"
	DeliverySucceeded  DeliveryState = "succeeded"
	DeliveryDeadLetter DeliveryState = "dead_letter"
	DeliveryCancelled  DeliveryState = "cancelled"
)

type AutomationDelivery struct {
	DeliveryID     string
	DedupeKey      string
	SubscriptionID string
	Status         DeliveryState
	Attempts       int
	NextAttemptAt  int
	LastError      string
	ResultRef      string
}

type AutomationOutbox struct {
	deliveries  map[string]*AutomationDelivery
	byKey       map[string]string
	SideEffects int
}

func NewAutomationOutbox() *AutomationOutbox {
	return &AutomationOutbox{
		deliveries: make(map[string]*AutomationDelivery),
		byKey:      make(map[string]string),
	}
}

// Enqueue applies the contract identity (dedupeKey, subscriptionId). A replay
// returns the original delivery; it must not create a second row or side effect.
func (o *AutomationOutbox) Enqueue(deliveryID, subscriptionID, dedupeKey string) (*AutomationDelivery, bool) {
	key := subscriptionID + "\x00" + dedupeKey
	if existing, ok := o.byKey[key]; ok {
		return o.deliveries[existing], false
	}
	delivery := &AutomationDelivery{
		DeliveryID:     deliveryID,
		DedupeKey:      dedupeKey,
		SubscriptionID: subscriptionID,
		Status:         DeliveryPending,
	}
	o.deliveries[deliveryID] = delivery
	o.byKey[key] = deliveryID
	return delivery, true
}

// Claim leases a pending delivery. The same delivery id is reused on replay.
func (o *AutomationOutbox) Claim(deliveryID string) (*AutomationDelivery, bool) {
	delivery, ok := o.deliveries[deliveryID]
	if !ok || delivery.Status != DeliveryPending {
		return nil, false
	}
	delivery.Status = DeliveryLeased
	return delivery, true
}

func (o *AutomationOutbox) Succeed(deliveryID, resultRef string) bool {
	delivery, ok := o.deliveries[deliveryID]
	if !ok || delivery.Status != DeliveryLeased {
		return false
	}
	delivery.Status = DeliverySucceeded
	delivery.ResultRef = resultRef
	o.SideEffects++
	return true
}

// Fail records one failed attempt. The eighth failure is permanent; earlier
// failures return to pending with 2s, 4s, 8s ... capped at 300s.
func (o *AutomationOutbox) Fail(deliveryID, cause string) bool {
	delivery, ok := o.deliveries[deliveryID]
	if !ok || delivery.Status != DeliveryLeased {
		return false
	}
	delivery.Attempts++
	delivery.LastError = cause
	if delivery.Attempts >= AutomationMaxAttempts {
		delivery.Status = DeliveryDeadLetter
		delivery.NextAttemptAt = 0
		return false
	}
	delay := AutomationBaseDelay
	for i := 1; i < delivery.Attempts; i++ {
		delay *= 2
		if delay > AutomationMaxDelay {
			delay = AutomationMaxDelay
		}
	}
	delivery.NextAttemptAt = delay
	delivery.Status = DeliveryPending
	return true
}

// Cancel is terminal for any delivery that has not succeeded, dead-lettered or
// already been cancelled. A cancelled delivery never becomes claimable again.
func (o *AutomationOutbox) Cancel(deliveryID string) bool {
	delivery, ok := o.deliveries[deliveryID]
	if !ok {
		return false
	}
	switch delivery.Status {
	case DeliverySucceeded, DeliveryDeadLetter, DeliveryCancelled:
		return false
	}
	delivery.Status = DeliveryCancelled
	return true
}

func (o *AutomationOutbox) Get(deliveryID string) (*AutomationDelivery, bool) {
	delivery, ok := o.deliveries[deliveryID]
	return delivery, ok
}
