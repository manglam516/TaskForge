package com.taskforge.api;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.TransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.json.JsonMapper;

@RestControllerAdvice
public class Problems {
    private static final Logger LOG = LoggerFactory.getLogger(Problems.class);
    private final JsonMapper mapper;

    public Problems(JsonMapper mapper) {
        this.mapper = mapper;
    }

    @ExceptionHandler(Exception.class)
    ProblemDetail handle(Exception exception, HttpServletRequest request, HttpServletResponse response) {
        if (exception instanceof Problem p) return detail(request, response, p);
        if (exception instanceof DataAccessException || exception instanceof TransactionException) {
            return detail(request, response, unavailable());
        }
        if (exception instanceof org.springframework.http.converter.HttpMessageNotReadableException) {
            return detail(request, response, Problem.invalid("Invalid JSON request body."));
        }
        if (exception instanceof MethodArgumentTypeMismatchException) {
            return detail(request, response, Problem.invalid("Invalid parameter."));
        }
        if (exception instanceof ErrorResponse error) {
            int status = error.getStatusCode().value();
            return detail(request, response, new Problem(status, "HTTP_" + status, "Request could not be processed."));
        }
        return detail(request, response, new Problem(500, "INTERNAL_ERROR", "Request failed."));
    }

    public static Problem unavailable() {
        return new Problem(503, "DATABASE_UNAVAILABLE", "Persistence unavailable.");
    }

    public void write(HttpServletRequest request, HttpServletResponse response, Problem p) throws IOException {
        var body = detail(request, response, p);
        response.setStatus(p.status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), body);
    }

    private ProblemDetail detail(HttpServletRequest request, HttpServletResponse response, Problem p) {
        String correlation = UUID.randomUUID().toString();
        response.setHeader("X-Correlation-ID", correlation);
        if (p.status >= 500) {
            LOG.atError().addKeyValue("correlationId", correlation).addKeyValue("code", p.code).log("Request failed");
        }
        ProblemDetail body = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(p.status), p.getMessage());
        body.setType(URI.create("urn:taskforge:problem:" + p.code.toLowerCase(Locale.ROOT).replace('_', '-')));
        body.setInstance(URI.create(request.getRequestURI()));
        body.setProperty("code", p.code);
        body.setProperty("correlationId", correlation);
        return body;
    }
}
