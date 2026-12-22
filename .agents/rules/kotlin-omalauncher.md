---
trigger: glob
globs: "*.kt"
---

# Kotlin Rules for Omalauncher Extended

- Never write `inline` functions in `:owl` (JVM 17 bytecode) that are called from `:app` (JVM 11 bytecode).
- Gate privileged Android permissions cleanly via `context.declares(...)` and keep `READ_SMS`, `SEND_SMS`, `READ_CALL_LOG`, and `WRITE_CALL_LOG` stripped from manifests.
- Never hardcode English UI strings in Kotlin/Compose (`HardcodedTextTest`); add strings to `strings.xml` and maintain 15-language parity (`strings_*.xml` and `.owl` translations).
- Do not enable `generateLocaleConfig` in Gradle or Android manifests.
- Update shared reactive state atomically with `MutableStateFlow.update { ... }` rather than non-atomic read-modify-write sequences.
- Avoid `!!` non-null assertions; prefer safe calls, early returns, or contextual checks.
- Preserve existing comment counts in `app/src/test/resources/comment-baseline.txt` and never introduce disallowed comments.
- Inside `View.apply { ... }` / `ComposeView.apply { ... }`, qualify singleton helper calls (e.g. `ObjectName.helper(...)`) and avoid names that collide with `android.view.View` methods like `setFocusable` so the receiver cannot silently shadow them.
- When updating `WindowManager.LayoutParams.flags`, compare only the flag bits you control (`((lp.flags xor nextFlags) and mask) != 0`) and preserve system-added bits such as `FLAG_HARDWARE_ACCELERATED`; prefer `updateViewLayout` over `removeViewImmediate` + `addView` for `ComposeView` overlays.
