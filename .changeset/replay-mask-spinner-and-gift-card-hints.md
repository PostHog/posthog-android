---
"posthog-android": patch
---

Session replay now also masks a `Spinner` whose `autofillHints` (API 26+) mark sensitive data, such as a card expiry year, and fields hinted `giftCardNumber`, `giftCardPIN` or `upiVirtualPaymentAddress`, when `maskAllTextInputs` is off.
