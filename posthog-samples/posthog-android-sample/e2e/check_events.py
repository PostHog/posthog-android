"""Fails unless every expected $app_action_invoked event was captured."""

import json
import sys

EXPECTED = [
    ("BaseNotesAppFunctionService#createNote", False, None, {"title": "e2e"}),
    ("BaseNotesAppFunctionService#deleteNote", True, "invalid_argument", None),
    ("platformEcho", False, None, {"message": "e2e"}),
    ("platformEcho", True, "invalid_argument", {"message": "fail"}),
]

captured = [json.loads(line) for line in open(sys.argv[1])]
actions = [e["properties"] for e in captured if e.get("event") == "$app_action_invoked"]

failures = []
for name, is_error, error_type, parameters in EXPECTED:
    match = [
        p
        for p in actions
        if p.get("$app_action_name", "").endswith(name)
        and p.get("$app_action_is_error") == is_error
        and p.get("$app_action_error_type") == error_type
        and p.get("$app_action_parameters") == parameters
        and p.get("$app_action_surface") == "app_function"
        and isinstance(p.get("$app_action_duration_ms"), int)
    ]
    if not match:
        failures.append(name)

if failures:
    print("missing events:", failures)
    print(json.dumps(actions, indent=2))
    sys.exit(1)
print(f"all {len(EXPECTED)} app function events captured")
