package com.householdfinance.contracts;

import java.util.List;
import static com.householdfinance.contracts.ContractReview.Decision;

/** Consumer handoff only: no provider IO, credentials, tracking URL or inferred acknowledgement. */
final class ProviderGuide {
  enum Channel { NETFLIX, SPOTIFY, GOOGLE_PLAY, APPLE, PAYPAL, OTHER }
  record Input(Long revision, Channel channel, Boolean acknowledged) {}
  record Route(Channel channel, String label) {}
  record Guide(Decision action, Channel channel, String label, String url, String instruction,
      String checkedOn, List<String> reminders) {}

  static List<Route> routes() {
    return List.of(new Route(Channel.NETFLIX, "Netflix directly"), new Route(Channel.SPOTIFY, "Spotify directly"),
        new Route(Channel.GOOGLE_PLAY, "Google Play"), new Route(Channel.APPLE, "Apple / App Store"),
        new Route(Channel.PAYPAL, "PayPal automatic payment"), new Route(Channel.OTHER, "Another provider or billing partner"));
  }

  static Guide prepare(Decision action, Channel channel) {
    String url = switch (channel) {
      case NETFLIX -> action == Decision.CANCEL ? "https://help.netflix.com/en/node/407" : "https://www.netflix.com/YourAccount";
      case SPOTIFY -> action == Decision.CANCEL ? "https://support.spotify.com/us/article/cancel-premium/" : "https://www.spotify.com/account/";
      case GOOGLE_PLAY -> "https://support.google.com/googleplay/answer/7018481";
      case APPLE -> "https://support.apple.com/en-ie/billing";
      case PAYPAL -> "https://www.paypal.com/ie/cshelp/article/what-is-an-automatic-payment-and-how-do-i-update-or-cancel-one-help240";
      case OTHER -> null;
    };
    String instruction = switch (channel) {
      case NETFLIX -> "Check the membership and billing partner in the correct Netflix account. Follow the official guidance for your recorded decision.";
      case SPOTIFY -> "Check who manages and bills the plan. A Family or Duo member cannot cancel the whole plan; the plan manager or billing partner must act.";
      case GOOGLE_PLAY -> "Use the Google Account that purchased the subscription. Available cancellation, resubscription and plan options depend on the subscription.";
      case APPLE -> "Use the Apple Account shown on the receipt. Check whether Apple or another company bills you before changing the subscription.";
      case PAYPAL -> "Review the merchant's automatic payment. Stopping a payment agreement does not establish termination of the underlying service; confirm the contract with the merchant. Renew or switch with the service provider.";
      case OTHER -> "Use the provider or billing partner named on your agreement or receipt. Find their official account page or contact channel yourself; this app has no verified link for them.";
    };
    String name = routes().stream().filter(route -> route.channel() == channel).findFirst().orElseThrow().label();
    return new Guide(action, channel, name, url, instruction, "2026-11-30", List.of(
        "Opening guidance does not send a request, renew or cancel anything. Complete and approve any action yourself with the provider.",
        "Check notice periods, fees, the affected plan and effective date before acting. If the provider is unavailable or the result is unclear, check with them before repeating the action.",
        "Return here to log what you actually attempted. Record confirmation only after reviewing provider evidence and the effective date. The app does not verify that evidence with the provider.",
        "Existing bills and forecasts stay unchanged. Review any linked recurring bill separately after confirmation."));
  }
}
