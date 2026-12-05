/** Immutable source and response markers for the packaged Product conformance scenario. */
export const MODEL = "deepseek-v4-pro";
export const CURRENT_MODEL = "deepseek-new-global-default";
export const API_KEY = "non-secret-offline-provider-smoke";
export const SESSION_ID = "distribution_smoke_session";
export const BRANCH_SESSION_ID = "distribution_smoke_branch";
export const PROFILE_BRANCH_SESSION_ID = "distribution_smoke_profile_branch";
export const HISTORICAL_BRANCH_SESSION_ID = "distribution_smoke_historical_branch";
export const MISSING_LINEAGE_SESSION_ID = "distribution_smoke_missing_lineage";
export const INTERRUPTED_SESSION_ID = "distribution_smoke_interrupted";
export const RECOVERY_SESSION_ID = "distribution_smoke_recovery";
export const DELIVERY_RECOVERY_SESSION_ID = "distribution_smoke_delivery_recovery";
export const LEASE_PROBE_SESSION_ID = "distribution_smoke_lease_probe";
export const FIRST_PROMPT = "Discover README.md without a command, then return the first packaged Provider marker.";
export const GENERATED_TITLE = "Discover packaged README";
export const FORKED_SNAPSHOT_TITLE = "Discover README.md without a comman…";
export const FIRST_FINAL = "Packaged Provider turn one ✅";
export const SECOND_PROMPT = "Continue this exact packaged session and return the second marker.";
export const SECOND_FINAL = "Packaged Provider turn two ✅";
export const THIRD_PROMPT = "Continue once more in this same packaged Runtime process.";
export const THIRD_FINAL = "Packaged Provider turn three ✅";
export const FOURTH_PROMPT =
  "Continue in a fresh packaged Runtime and add a verified subtract operation.";
export const FOURTH_FINAL = "Packaged cross-process project grant turn four ✅";
export const SOURCE_PROMPT = "Continue only the unchanged source branch.";
export const SOURCE_FINAL = "Packaged source branch continued ✅";
export const PROFILE_PROMPT =
  "Continue from the source on the explicitly selected current profile.";
export const PROFILE_FINAL = "Packaged current-model-profile branch continued ✅";
export const HISTORICAL_PROMPT =
  "Continue only from the first completed turn selected by exact version.";
export const HISTORICAL_FINAL = "Packaged historical branch continued ✅";
export const INTERRUPTED_PROMPT =
  "Change InterruptedRecovery.value to two, then continue analysis; the host will be interrupted during the next Provider turn.";
export const RECOVERY_PROMPT =
  "Recover the exact interrupted change safely and compile it without blindly repeating the write.";
export const RECOVERY_FINAL = "Packaged interrupted change recovered and verified safely ✅";
export const PARTIAL_DELIVERY_PROMPT =
  "Change DeliveryRecovery.value to two, then stop before verification.";
export const PARTIAL_DELIVERY_FINAL =
  "The requested code change is present, but verification is still required.";
export const DELIVERY_RECOVERY_PROMPT =
  "Finish the exact partial delivery: inspect it and run complete verification without an unrelated edit.";
export const DELIVERY_RECOVERY_FINAL =
  "The exact prior change is now verified ✅";
export const PRIVATE_TOOL_REASONING = "inspect packaged README privately";
export const PRIVATE_FINAL_REASONING = "verify packaged answer privately";
export const REPOSITORY_INSTRUCTION_MARKER =
  "packaged-repository-instruction-context-marker";
export const INITIAL_CALCULATOR = `public final class Calculator {
    private Calculator() {}

    public static int add(int left, int right) {
        return left - right;
    }

    public static int multiply(int left, int right) {
        return left + right;
    }
}
`;
export const CALCULATOR_AFTER_FIRST_PATCH = INITIAL_CALCULATOR.replace(
  "return left - right;",
  "return left + right;",
);
export const BROKEN_MULTIPLY_METHOD = `public static int multiply(int left, int right) {
        return left + right;
    }`;
export const FIXED_MULTIPLY_METHOD = `public static int multiply(int left, int right) {
        return left * right;
    }`;
export const CALCULATOR_AFTER_SECOND_PATCH = CALCULATOR_AFTER_FIRST_PATCH.replace(
  BROKEN_MULTIPLY_METHOD,
  FIXED_MULTIPLY_METHOD,
);
export const SUBTRACT_METHOD = `public static int subtract(int left, int right) {
        return left - right;
    }`;
export const FINAL_CALCULATOR = CALCULATOR_AFTER_SECOND_PATCH.replace(
  "    public static int multiply",
  `    ${SUBTRACT_METHOD}\n\n    public static int multiply`,
);
export const INITIAL_CALCULATOR_TEST = `import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public final class CalculatorTest {
}
`;
export const CALCULATOR_TEST = `import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public final class CalculatorTest {
    @Test
    void add() {
        assertEquals(3, Calculator.add(1, 2), "add");
        System.out.println("calculator-add-ok");
    }
}
`;
export const CALCULATOR_TEST_AFTER_SECOND_PATCH = CALCULATOR_TEST.replace(
  `        System.out.println("calculator-add-ok");
    }
}`,
  `        System.out.println("calculator-add-ok");
    }

    @Test
    void multiply() {
        assertEquals(6, Calculator.multiply(2, 3), "multiply");
        System.out.println("calculator-ok");
    }
}`,
);
export const FINAL_CALCULATOR_TEST = CALCULATOR_TEST_AFTER_SECOND_PATCH.replace(
  "        System.out.println(\"calculator-ok\");",
  `        assertEquals(5, Calculator.subtract(7, 2), "subtract");
        System.out.println("calculator-ok");`,
);
export const TEST_AFTER_INTERRUPTED_RECOVERY = FINAL_CALCULATOR_TEST.replace(
  "\n}\n",
  `

    @Test
    void interruptedRecovery() {
        assertEquals(2, InterruptedRecovery.value(), "interrupted recovery");
    }
}
`,
);
export const TEST_AFTER_DELIVERY_RECOVERY = TEST_AFTER_INTERRUPTED_RECOVERY.replace(
  "\n}\n",
  `

    @Test
    void deliveryRecovery() {
        assertEquals(2, DeliveryRecovery.value(), "delivery recovery");
    }
}
`,
);
export const MOVED_SOURCE = "final class Moved {}\n";
export const CREATED_SOURCE = "final class Created {}\n";
export const OBSOLETE_SOURCE = "obsolete\n";
export const INITIAL_DELIVERY_RECOVERY_SOURCE =
  "final class DeliveryRecovery { static int value() { return 1; } }\n";
export const FINAL_DELIVERY_RECOVERY_SOURCE =
  "final class DeliveryRecovery { static int value() { return 2; } }\n";
export const INITIAL_INTERRUPTED_RECOVERY_SOURCE =
  "final class InterruptedRecovery { static int value() { return 1; } }\n";
export const FINAL_INTERRUPTED_RECOVERY_SOURCE =
  "final class InterruptedRecovery { static int value() { return 2; } }\n";
export const SMOKE_POM = `<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>io.github.ohyusu.longo.fixtures</groupId>
  <artifactId>product-distribution-smoke</artifactId>
  <version>1.0.0</version>
  <properties>
    <maven.compiler.release>17</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <dependencies>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>6.1.3</version>
      <scope>test</scope>
    </dependency>
  </dependencies>
  <build>
    <sourceDirectory>src</sourceDirectory>
    <testSourceDirectory>test</testSourceDirectory>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-resources-plugin</artifactId>
        <version>3.5.0</version>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.15.0</version>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.5.6</version>
      </plugin>
    </plugins>
  </build>
</project>
`;
