package com.ticketing.reservation.recovery;

import com.ticketing.stock.restore.RestoreReason;
import jakarta.validation.constraints.NotNull;

public record RestoreRequest(@NotNull RestoreReason reason) {}