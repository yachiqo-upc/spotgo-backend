package com.yachiqo.spotgo.billing.application;

import java.util.List;
import java.util.UUID;

public record SubscriptionSpotsActivated(UUID tenantId, List<UUID> spotIds) {
    public SubscriptionSpotsActivated {
        spotIds = List.copyOf(spotIds);
    }
}
