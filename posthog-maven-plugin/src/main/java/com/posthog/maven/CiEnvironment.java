package com.posthog.maven;

import java.util.Map;

/** Tells a CI build from a local one by the environment variables CI services set. */
final class CiEnvironment {
    // Most CI services set CI. These are the ones that do not.
    private static final String[] CI_SERVICE_VARIABLES = {
        "JENKINS_URL", "TF_BUILD", "TEAMCITY_VERSION", "CODEBUILD_BUILD_ID"
    };

    private CiEnvironment() {}

    static boolean isCi(Map<String, String> environment) {
        String ci = environment.get("CI");
        if (isSet(ci) && !ci.trim().equalsIgnoreCase("false") && !ci.trim().equals("0")) {
            return true;
        }
        for (String name : CI_SERVICE_VARIABLES) {
            if (isSet(environment.get(name))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSet(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
