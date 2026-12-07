---
"posthog-android": patch
---

Mask `ImageView`s in session replay whose drawable is an `InsetDrawable` or `LayerDrawable` (including `TransitionDrawable` and `RippleDrawable`) wrapping a bitmap
