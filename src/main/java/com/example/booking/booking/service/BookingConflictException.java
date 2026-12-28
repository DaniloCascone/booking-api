package com.example.booking.booking.service;

/**
 * The requested interval overlaps an existing booking for the same resource (decision 15). Deliberately carries no
 * database cause or details: nothing about SQL or the conflicting booking may reach the client (decision 16).
 */
public class BookingConflictException extends RuntimeException {

	public BookingConflictException() {
		super("Booking interval overlaps an existing booking");
	}

}
