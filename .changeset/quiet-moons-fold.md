---
"posthog-android": patch
---

Session replay masks an `ImageView` whose drawable is an `InsetDrawable` or a `LayerDrawable` (including `TransitionDrawable` and `RippleDrawable`) that holds a bitmap, or any other drawable that is masked when it is not wrapped, when image masking is on. Wrappers that hold only `ColorDrawable`, `GradientDrawable` and `VectorDrawable` children stay unmasked.
