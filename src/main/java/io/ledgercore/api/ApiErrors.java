package io.ledgercore.api;

import java.net.URI;

import io.ledgercore.domain.LedgerException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import static io.ledgercore.domain.LedgerException.Code.INTERNAL_ERROR;
import static io.ledgercore.domain.LedgerException.Code.INVALID_REQUEST;
import static io.ledgercore.domain.LedgerException.Code.UNAUTHORIZED;

@RestControllerAdvice
final class ApiErrors extends ResponseEntityExceptionHandler {
	private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

	@ExceptionHandler(LedgerException.class)
	ResponseEntity<ProblemDetail> rejection(LedgerException exception, HttpServletRequest request) {
		ProblemDetail problem = Problems.from(exception.code(), exception.getMessage(), RequestContextFilter.id(request),
				URI.create(request.getRequestURI()));
		ResponseEntity.BodyBuilder response = ResponseEntity.status(problem.getStatus());

		if (exception.code() == UNAUTHORIZED) {
			response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
		}

		return response.body(problem);
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<ProblemDetail> unexpected(Exception exception, HttpServletRequest request) {
		LOG.error("Ledger request failed requestId={} exception={}", RequestContextFilter.id(request),
				exception.getClass().getSimpleName());

		return rejection(new LedgerException(INTERNAL_ERROR, "The ledger could not complete the request."), request);
	}

	@Override
	protected ResponseEntity<Object> handleExceptionInternal(Exception exception, Object body,
			HttpHeaders headers, org.springframework.http.HttpStatusCode status,
			org.springframework.web.context.request.WebRequest request) {
		if (request instanceof org.springframework.web.context.request.ServletWebRequest servlet) {
			HttpServletRequest http = servlet.getRequest();
			ProblemDetail problem;

			if (exception instanceof MethodArgumentNotValidException
					|| exception instanceof MethodArgumentTypeMismatchException
					|| exception instanceof HandlerMethodValidationException
					|| exception instanceof HttpMessageNotReadableException) {
				problem = Problems.from(INVALID_REQUEST, "Request fields or parameters are invalid.",
						RequestContextFilter.id(http), URI.create(http.getRequestURI()));
			} else {
				problem = ProblemDetail.forStatus(status);
				problem.setInstance(URI.create(http.getRequestURI()));
				problem.setProperty("requestId", RequestContextFilter.id(http));
				problem.setProperty("code", status.value() == 404 ? "NOT_FOUND" : "HTTP_" + status.value());
			}

			return super.handleExceptionInternal(exception, problem, headers, status, request);
		}

		return super.handleExceptionInternal(exception, body, headers, status, request);
	}
}
