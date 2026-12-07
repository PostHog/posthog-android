---
"posthog-android": patch
---

Session replay masks an `ImageView` whose drawable wraps a bitmap in an `InsetDrawable` or a `LayerDrawable` (including `TransitionDrawable` and `RippleDrawable`) when image masking is on. Wrappers that hold only vectors and plain fills stay unmasked.
