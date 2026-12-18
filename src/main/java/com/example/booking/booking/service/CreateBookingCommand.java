package com.example.booking.booking.service;

import java.time.Instant;
import java.util.UUID;

public record CreateBookingCommand(UUID resourceId, Instant startTime, Instant endTime) {

}
