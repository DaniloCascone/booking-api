package com.example.booking.common.web;

import java.util.ArrayList;
import java.util.List;

import com.example.booking.booking.service.BookingConflictException;
import com.example.booking.booking.service.InvalidBookingException;
import com.example.booking.booking.service.ResourceNotFoundException;
import com.example.booking.idempotency.service.IdempotencyKeyReusedException;
import com.example.booking.ratelimit.service.RateLimitExceededException;

import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Renders errors as Problem Details (RFC 9457, decision 10). Spring MVC exceptions (malformed body, missing header,
 * constraint violations) keep the 400 status chosen by the base class; validation problems get an {@code errors}
 * property listing the offending fields. Details never contain the request body.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

	static final String ERRORS_PROPERTY = "errors";

	static final String CONFLICT_DETAIL = "The requested time interval overlaps an existing booking for this resource.";

	static final String IDEMPOTENCY_KEY_REUSED_DETAIL = "The Idempotency-Key was already used with a different request body.";

	static final String RATE_LIMITED_DETAIL = "Too many booking requests. Retry after the number of seconds in the Retry-After header.";

	@ExceptionHandler(InvalidBookingException.class)
	ProblemDetail handleInvalidBooking(InvalidBookingException ex) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid booking request.");
		problem.setProperty(ERRORS_PROPERTY, ex.getViolations()
			.stream()
			.map(violation -> new ValidationError(violation.field(), violation.message()))
			.toList());
		return problem;
	}

	@ExceptionHandler(ResourceNotFoundException.class)
	ProblemDetail handleResourceNotFound(ResourceNotFoundException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND,
				"Resource " + ex.getResourceId() + " does not exist.");
	}

	/** Fixed detail (decision 16): no SQL, constraint names or data of the conflicting booking. */
	@ExceptionHandler(BookingConflictException.class)
	ProblemDetail handleBookingConflict(BookingConflictException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, CONFLICT_DETAIL);
	}

	/** Fixed detail: reveals nothing of the request stored under the key. */
	@ExceptionHandler(IdempotencyKeyReusedException.class)
	ProblemDetail handleIdempotencyKeyReused(IdempotencyKeyReusedException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, IDEMPOTENCY_KEY_REUSED_DETAIL);
	}

	/** 429 with Retry-After in whole seconds (decisions 3, 25). */
	@ExceptionHandler(RateLimitExceededException.class)
	ResponseEntity<ProblemDetail> handleRateLimitExceeded(RateLimitExceededException ex) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMITED_DETAIL);
		return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
			.header(HttpHeaders.RETRY_AFTER, Long.toString(ex.getRetryAfterSeconds()))
			.body(problem);
	}

	@Override
	protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		ProblemDetail problem = ex.getBody();
		problem.setProperty(ERRORS_PROPERTY, fieldErrors(ex.getFieldErrors()));
		return handleExceptionInternal(ex, problem, headers, status, request);
	}

	@Override
	protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		List<ValidationError> errors = new ArrayList<>();
		for (ParameterValidationResult result : ex.getParameterValidationResults()) {
			if (result instanceof ParameterErrors parameterErrors) {
				errors.addAll(fieldErrors(parameterErrors.getFieldErrors()));
			}
			else {
				String name = parameterName(result);
				for (MessageSourceResolvable error : result.getResolvableErrors()) {
					errors.add(new ValidationError(name, error.getDefaultMessage()));
				}
			}
		}
		ProblemDetail problem = ex.getBody();
		problem.setProperty(ERRORS_PROPERTY, errors);
		return handleExceptionInternal(ex, problem, headers, status, request);
	}

	private static List<ValidationError> fieldErrors(List<FieldError> fieldErrors) {
		return fieldErrors.stream()
			.map(error -> new ValidationError(error.getField(), error.getDefaultMessage()))
			.toList();
	}

	private static String parameterName(ParameterValidationResult result) {
		RequestHeader header = result.getMethodParameter().getParameterAnnotation(RequestHeader.class);
		if (header != null && !header.value().isEmpty()) {
			return header.value();
		}
		return result.getMethodParameter().getParameterName();
	}

	record ValidationError(String field, String message) {
	}

}
