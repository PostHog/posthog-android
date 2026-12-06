---
"posthog-android": patch
---

Session replay keeps password fields masked when `maskAllTextInputs` is off, including number password fields (`numberPassword`, typical for PINs) and password fields that also carry flags such as `textNoSuggestions`. The check now reads the input class and variation from `inputType` instead of comparing `inputType - 1` against the password variations, which only matched text passwords without flags. Text URI fields were masked by that comparison by accident and are now treated like other text fields.
