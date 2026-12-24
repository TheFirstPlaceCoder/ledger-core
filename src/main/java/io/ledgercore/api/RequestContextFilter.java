package io.ledgercore.api;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ledgercore.application.RequestKey;
import io.ledgercore.domain.LedgerException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import static io.ledgercore.domain.LedgerException.Code.FORBIDDEN;
import static io.ledgercore.domain.LedgerException.Code.UNAUTHORIZED;

@Component("ledgerRequestContextFilter")
final class RequestContextFilter extends OncePerRequestFilter {
	static final String REQUEST_ID = "X-Request-Id";
	static final String KEY = "Idempotency-Key";
	private static final String CALLER = RequestContextFilter.class.getName() + ".caller";
	private static final String CORRELATION = RequestContextFilter.class.getName() + ".id";
	private static final String BEARER = "Bearer ";

	private final AccessSettings settings;
	private final ObjectMapper json;

	RequestContextFilter(AccessSettings settings, ObjectMapper json) {
		this.settings = settings;
		this.json = json;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		UUID id = requestId(request.getHeader(REQUEST_ID));
		request.setAttribute(CORRELATION, id);
		response.setHeader(REQUEST_ID, id.toString());

		try (MDC.MDCCloseable ignored = MDC.putCloseable("requestId", id.toString())) {
			String path = request.getServletPath();
			if (path.startsWith("/api/")) {
				Caller caller = authenticate(request.getHeader(HttpHeaders.AUTHORIZATION));

				if (caller == null) {
					ProblemDetail problem = Problems.from(UNAUTHORIZED, "A valid bearer token is required.", id,
							URI.create(request.getRequestURI()));
					response.setStatus(problem.getStatus());
					response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
					response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
					json.writeValue(response.getOutputStream(), problem);
					return;
				}

				request.setAttribute(CALLER, caller);
			}

			chain.doFilter(request, response);
		}
	}

	static UUID id(HttpServletRequest request) {
		return (UUID) request.getAttribute(CORRELATION);
	}

	static Caller caller(HttpServletRequest request) {
		if (request.getAttribute(CALLER) instanceof Caller authenticated) {
			return authenticated;
		}

		throw new LedgerException(UNAUTHORIZED, "A valid bearer token is required.");
	}

	static RequestKey key(HttpServletRequest request) {
		return new RequestKey(caller(request).scope(), request.getHeader(KEY));
	}

	private Caller authenticate(String authorization) {
		if (authorization == null || !authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
			return null;
		}

		byte[] actual = authorization.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8);
		if (matches(settings.clientToken(), actual)) {
			return new Caller(settings.clientScope(), false);
		}

		return matches(settings.adminToken(), actual) ? new Caller("admin." + settings.clientScope(), true) : null;
	}

	private static boolean matches(String expected, byte[] actual) {
		return !expected.isEmpty() && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual);
	}

	private static UUID requestId(String header) {
		if (header != null && header.length() == 36) {
			try {
				return UUID.fromString(header);
			} catch (IllegalArgumentException ignored) {
				return UUID.randomUUID();
			}
		}

		return UUID.randomUUID();
	}

	record Caller(String scope, boolean admin) {
		void requireAdmin() {
			if (!admin) {
				throw new LedgerException(FORBIDDEN, "An administrator token is required.");
			}
		}
	}
}
