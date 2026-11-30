# Code Review

Use this skill when reviewing a change before merge.

1. Read the task contract and list the files the change is allowed to touch.
2. Identify the root cause and the reverse-proof command that demonstrates it.
3. Check same-source consumers, not only the reported entry point.
4. Look for hidden second read sources, compatibility shells, and compensation code.
5. Verify tests assert behavior rather than implementation trivia.
6. Report findings as severity, location, evidence, and the smallest corrective action.

Do not approve based on a green aggregate when the relevant test did not execute.
