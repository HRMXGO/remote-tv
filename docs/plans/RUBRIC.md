# Cross-evaluation rubric

Score the OTHER planner's plan. Each criterion is scored 0.00–10.00 with two decimals,
and every score needs a written justification citing specific sections of the plan.
The total is the weighted average, reported with two decimals.

| # | Criterion | Weight |
|---|---|---|
| 1 | Technical feasibility on Samsung Tizen + Raspberry Pi 4 (claims correct, verifiable, unverified items flagged) | 20% |
| 2 | Handling of the hard problems: power-on from off, menu/settings navigation without screen visibility, end-to-end latency | 20% |
| 3 | Architecture quality: brain/executor split, channel fallback, cloud + local AI provider abstraction, path to minimal hardware | 15% |
| 4 | User experience: voice + keyboard flows, fast path, feedback, error handling, onboarding/pairing | 10% |
| 5 | Security, privacy and operations (LAN auth, secrets, voice data, updates, observability) | 10% |
| 6 | Actionability: phases, exit criteria, test and eval plan, definition of done | 15% |
| 7 | Honesty and rigor: risks, open decisions, sources, no hand-waving | 10% |

## Calibration (to prevent inflation)

- 9.00+ means: you would hand this plan to an engineering team today with only cosmetic edits.
- 7.00–8.99: solid but has gaps a senior engineer would have to fix before starting.
- Below 7.00: material errors or missing pieces.
- Any factual error about a protocol, port, library, or hardware capability caps
  criterion 1 at 7.00 unless the plan itself flagged it as unverified.

## Output

Write `cross_eval_round<N>_<YYYYMMDD_HHMMSS>.md` in YOUR OWN folder containing:
per-criterion score and justification; weighted total; top 5 strengths to keep;
top 5 defects, each with a concrete required fix; any factual errors found.

## Acceptance bar

A plan wins only with a weighted score strictly above 9.00. If no plan clears the bar,
each planner revises its own plan (next version, with a changelog that addresses every
defect it received), then both are scored again. Maximum 3 rounds before escalating to the owner.
