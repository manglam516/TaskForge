package com.taskforge.jobs;

import com.taskforge.api.Problem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class SubmissionTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    private Submission parse(String json) {
        return Submission.parse(mapper.readTree(json));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            """
            {"type":"DEMO_TASK","payload":{"durationMs":30001}}
            """,
            """
            {"type":"DEMO_TASK","payload":{"durationMs":100,"failFirstAttempts":4}}
            """,
            """
            {"type":"DEMO_TASK","payload":{"durationMs":0},"maxAttempts":11}
            """,
            """
            {"type":"DEMO_TASK","payload":{"durationMs":0},"timeoutSeconds":301}
            """,
            """
            {"type":"DEMO_TASK","payload":{"durationMs":0},"timing":{"mode":"DELAYED","delaySeconds":0}}
            """,
            """
            {"type":"NOTIFICATION","payload":{"recipient":"https://example.org","message":"hi"}}
            """,
            """
            {"type":"REPORT_GENERATION","payload":{"rows":[{"amount":"9"}]}}
            """,
            """
            {"type":"CSV_PROCESSING","payload":{"csv":"a,b\\n1"}}
            """,
            """
            {"type":"CSV_PROCESSING","payload":{"csv":"a,b\\n1,2"},"timing":{"mode":"IMMEDIATE","at":"now"}}
            """
    })
    void rejectsUnsafeOrAmbiguousInput(String json) {
        assertThatThrownBy(() -> parse(json)).isInstanceOf(Problem.class);
    }

    @Test
    void acceptsBoundedCsvAndAppliesDefaults() {
        var csv = parse("""
                {"type":"CSV_PROCESSING","payload":{"csv":"name,count\\na,2"}}
                """);
        assertThat(csv.priority()).isEqualTo(Job.Priority.NORMAL);
        assertThat(csv.timeoutSeconds()).isEqualTo(30);
        assertThat(csv.maxAttempts()).isEqualTo(3);
    }

    @Test
    void fingerprintsIgnoreObjectOrderAndPreserveArrayOrder() {
        var first = parse("""
                {"type":"NOTIFICATION","payload":{"recipient":"demo","message":"hi"}}
                """);
        var second = parse("""
                {"payload":{"message":"hi","recipient":"demo"},"type":"NOTIFICATION"}
                """);
        assertThat(first.fingerprint()).isEqualTo(second.fingerprint());
        String report = """
                {"type":"REPORT_GENERATION","payload":{"rows":[{"amount":1},{"amount":2}]}}
                """;
        assertThat(parse(report).fingerprint()).isNotEqualTo(
                parse(report.replace('1','3').replace('2','1').replace('3','2')).fingerprint());
    }

    @Test
    void cancellationStateMatrix() {
        assertThat(Job.State.values()).filteredOn(Job.State::cancellable)
                .containsExactlyInAnyOrder(Job.State.SCHEDULED, Job.State.QUEUED, Job.State.RETRY_PENDING);
    }
}
