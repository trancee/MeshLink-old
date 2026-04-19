> never use the `anthropic` provider, only use models from the `github-copilot` provider when spawning subagents, use the command `pi --models "github-copilot/*" --list-models` to find available models and only use the latest version of each family, make sure `subagent_list` works

> for long-running subagents check every 30 seconds to see their status and always wait for all of them to complete before proceeding

> /agent-memory setup (should have been done with `agent-pi`)

# Plan

> /double-check-plan

# Code

> /audit
> /code-review
> /double-check
> /performance

> /skill:kotlin-multiplatform-expert analyze the codebase and propose changes to be aligned with the coding standards, naming conventions and best practices

> /skill:quality-playbook

> /skill:code-maturity-assessor

> /skill:review-code
 Step 1: Analyze Current Changes
 Step 2: Formatting and Lint Checks
 Step 3: Security Scanning
 Step 3: Security Scanning (SAST)
 Step 4: Accessibility Audit
 Step 5: Review Council
 ### Security Engineer
 ### QA Lead
 ### DevX Engineer
 ### Domain Specialist (Kotlin/KMP)
 Step 6: Consolidated Review Report
 ### Critical / Blocking Issues
 ### High Priority Issues
 ### Medium Priority Issues
 ### Low Priority / Suggestions
 ### Review Decision Summary
 ### CHECKPOINT
 Step 7: Apply Fixes
 ### CHECKPOINT
 Step 8: Commit
 Step 9: Track Deferred Work
 Step 10: Hand Off — STOP 

`proceed` multiple times until satisfactory

# Optimization

> analyze the Pure Kotlin crypto implementation, create benchmarks, and optimize for maximum speed

# Test

> do a code coverage gap analysis and improve the tests to achieve 100% code coverage overall

> /skill:coverage-analysis

# Security

> make sure the security-related data classes use constant time equals

> /skill:wycheproof-crypto-test-vectors analyze the codebase and find all the algorithms that are used, then add the test vectors to validate their implementation

> /skill:security-review
 ### Step 1: Scope Resolution
 ### Step 2: Dependency Audit
 ### Step 3: Secrets & Exposure Scan
 ### Step 4: Vulnerability Deep Scan
 ### Step 5: Cross-File Data Flow Analysis
 ### Step 6: Self-Verification Pass
 ### Step 7: Security Report
 ### Step 8: Patches

> /skill:zeroize-audit
> /skill:vector-forge
> /skill:crypto-protocol-diagram
> /skill:wycheproof

> /skill:constant-time-analysis
> /skill:constant-time-testing

`proceed` multiple times until satisfactory

# Documentation

> analyze the codebase and update the docs to reflect the implementation

> /skill:diataxis go through all the documentation and propose changes to be aligned with the Diátaxis framework

`proceed` multiple times until satisfactory

### Notes

 Note: Kover (JetBrains' KMP-native coverage tool) is incompatible with the `com.android.kotlin.multiplatform.library` AGP plugin as of 2026-04. JaCoCo covers JVM test execution which runs all `commonMain` + `commonTest` code — the same test suite CI depends on.

# Debug

> /skill:gh-cli analyze the GitHub Actions run <URL> and fix the issues

# Skill

> create a new skill from reading the documentation at https://diataxis.fr
