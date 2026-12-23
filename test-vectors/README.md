# Test vectors

These JSON files are the acceptance tests for the Mutator logic of the Swift and Kotlin SDKs:
- A/B-test variant assignment;
- remote config conditions;
- segment matching.

They were produced by running the original TypeScript code of the Magnus React Native SDK 10.2.5 (the
`mutator` and `segment-utils` packages) through an internal generator. Do not edit them by hand. A port must
reproduce every case exactly, including the quirks of the original.

The logic of those packages is unchanged in 11.0.0, the first version published on npm:
[`@magnus-ms/react-native-mutator`](https://www.npmjs.com/package/@magnus-ms/react-native-mutator) and
[`@magnus-ms/react-native-segment-utils`](https://www.npmjs.com/package/@magnus-ms/react-native-segment-utils).

## File format

```json
{ "source": { "mutator": "10.2.5", "segment-utils": "10.2.5", "semver": "…", "lodash": "…" },
  "cases": [ { "name": "…", "input": { … }, "output": … } ] }
```

- `source` lists the library versions the vectors were taken from.
- Case names are unique within a file.

| File | TS code | `input` | `output` |
|---|---|---|---|
| `js.json` | JS semantics | `{kind: "value", v}` / `{kind: "compare", a, b}` | `{string, number, truthy}` / `{lt, le, gt, ge, strictEq, sameValueZero}` |
| `merge.json` | `lodash/merge(target, source)` | `{target, source}` | the result after a JSON round trip |
| `semver.json` | `semver` | `{fn: "clean" \| "coerce", v}` / `{fn: "cmp", a, op, b}` | string, `null` or bool |
| `segments.json` | `isFitUserProps(segments, props)` | `{segments, props}` | bool |
| `event-counters.json` | `isFitEventCounters(conditions, counters)` | `{conditions, counters}` | bool |
| `idfm.json` | `isFitIDFM(condition, idfm)` | `{condition, idfm}` | bool |
| `conditions.json` | `conditions.activate` | `{conditions, parameters, props, counters}` | `{values}` |
| `experiments.json` | `experiments.activate` | `{experiments, parameters, props, counters, savedVariants, strat, random}` | `{values, selectedVariants, randomConsumed}` |
| `activation.json` | `Mutator.setAttribution` + `Mutator.activate`, without storage | `{cache, deviceProps, userProps, ids, counters, savedVariants, attribution, random}` | `{values, newVariants, allVariants, randomConsumed}` |
| `normalize.json` | the web SDK's normalization of config values against typed defaults | `{values, defaults}` | object |

## Conventions

- **Missing vs `null`.** A key missing from an input means JS `undefined`. An explicit `null` means `null`. The two can behave differently: for example, segments `set` / `not_set` test `=== undefined`, and a stratification row without a `source` field does not match a `null` param.
- **Errors.** `{"error": true}` means the TS function threw. Such cases have no `randomConsumed`.
- **Randomness.**
  - `random` is the sequence `Math.random()` returned, in order.
  - Every case consumes exactly all of its numbers, and `randomConsumed` is how many there were.
  - In `experiments.activate`, for each experiment that is evaluated, they are consumed in this order:
    1. `_.sample` among the stratified candidates, as `list[floor(r * n)]`, only when the list is not empty;
    2. the choice `r * 100` against cumulative shares, only without a stratified or suggested pick;
    3. `r < percentage / 100`, only when a variant was chosen and not rejected for a conflict.
- **Numbers.**
  - `-0` is written literally (`js.json`).
  - In `js.json`, `"number": null` means `NaN`.
  - Private-use characters and noncharacters are written as `\uXXXX` escapes.
- **semver.** `clean(v, {loose: true})` and `coerce(v, {loose: true})` return the version string or `null`. `cmp(a, op, b)` is called without options. That is how `segment-utils` calls them. `cmp` with an unknown operator throws.
- **`values`** are built as `_mapValues(_keyBy(parameters, "key"), "value")`, so with duplicate keys the last parameter wins. A value produced by `JSON.stringify` (`merge_value`) should be compared after parsing, not as a string: the key order follows JS rules.
- **`strat` (experiments.json).**
  - The case calls `Stratification.setStats(stats)`, `setSuggestion(suggestion)`, then `setParams(params ?? {})` before `activate`.
  - `params` is merged into the initial `{country: null, source: null, campaign_id: null}`, so a key left out stays `null`.
  - A case without `strat` sets nothing.
- **`savedVariants`.**
  - In `experiments.json` it is always present: `null` means first launch (`new_users_only` experiments may enroll), and `{}` means not first launch.
  - In `activation.json` a missing `savedVariants` means `null`, as RN does.
  - Keys are experiment ids, values are variant ids or `"skipped"`.
- **`activation.json`.**
  - `props` is built as `{geo_country: cache.country, ...deviceProps, ...userProps, idfa, idfv, idfm}`.
  - The stratification country comes from `cache.country`.
  - A cache without `country` makes both `geo_country` and the stratification country `undefined`, which is not the same as `null`:
    - segments `set` fail and `not_set` pass, while a `null` country is "set";
    - an `undefined` param matches no stratification row (lodash `matches` needs the key to exist), so the choice falls back to random, while `null` matches rows with an explicit `null` country.
  - When `attribution` is present, `setAttribution({source, campaign_id})` was called before `activate`; both keys are always given. When it is absent, it was never called, so `source` and `campaign_id` stay `null`.
  - `newVariants` lists the selected variants without `"skipped"`, in ascending experiment-id order.
  - `allVariants` is `{...savedVariants, ...selected}`.
  - `active_experiments` and `session_first` are not used: the mobile SDKs never request them.
