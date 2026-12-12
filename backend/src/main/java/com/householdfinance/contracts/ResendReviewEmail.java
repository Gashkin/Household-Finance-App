package com.householdfinance.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class ResendReviewEmail implements ReviewEmailTransport {
  private final String token;
  private final String from;
  private final ObjectMapper json;
  private HttpClient client;

  private synchronized HttpClient client() {
    if (client == null) client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    return client;
  }

  ResendReviewEmail(@Value("${REMINDER_EMAIL_API_KEY:}") String token,
      @Value("${REMINDER_EMAIL_FROM:}") String from, ObjectMapper json) {
    this.token = token; this.from = from; this.json = json;
  }

  @Override public boolean configured() {
    return !token.isBlank() && from.matches("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
  }

  @Override public Result verification(String address, String code, String key) {
    return send(address, key, "Verify review reminder email",
        "Your verification code is: " + code + "\n\nEnter it in the Finance App within 10 minutes. "
        + "This does not enable reminders. If you did not request this, ignore this email.");
  }

  @Override public Result reminder(String address, String key) {
    return send(address, key, "You have a review to check",
        "A review is due. Open your Finance App and check Planning > Contracts & subscriptions > Review inbox."
        + "\n\nManage email reminders in Contracts & subscriptions. The app must be running to send reminders.");
  }

  @Override public Result riskReminder(String address, String key) {
    return send(address, key, "You have something to check",
        "Open your Finance App and check Money risks. You can manage these email reminders there.");
  }

  private Result send(String address, String key, String subject, String text) {
    if (!configured()) return Result.FAILED;
    try {
      var payload = json.writeValueAsString(Map.of("from", from, "to", List.of(address),
          "subject", subject, "text", text));
      var request = HttpRequest.newBuilder(URI.create("https://api.resend.com/emails"))
          .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token)
          .header("Idempotency-Key", key).header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
      int status = client().send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
      if (status >= 200 && status < 300) return Result.ACCEPTED;
      return status == 409 || status == 429 || status >= 500 ? Result.RETRY : Result.FAILED;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Result.RETRY;
    } catch (Exception e) {
      // Never log credentials, addresses, codes, payloads or provider responses.
      return Result.RETRY;
    }
  }
}
