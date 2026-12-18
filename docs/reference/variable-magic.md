# Variable::Magic compatibility

PerlOnJava includes a Java-backed subset of `Variable::Magic` for scalar
variables. It supports `wizard(data => $callback, set => $callback)`, `cast`,
`getdata`, and `dispell`. A data constructor runs in scalar context on the first
cast and receives a reference to the variable followed by the extra cast
arguments. Casting the same wizard again is idempotent and preserves the
original data. A set callback runs in scalar context after a scalar changes;
its arguments are a reference to the updated variable and the wizard's data.
`dispell` stops later callbacks for that wizard.

The current implementation does not run get, clear, free, copy, or local
callbacks. It also does not support array or hash variables, operation hooks,
or the module's capability constants. Requesting an unsupported wizard option
raises an explicit error. The implementation uses scalar-owned state so data
and hooks are retained with the target variable.

The project-owned regressions are
[`variable_magic_data_api.t`](../../src/test/resources/unit/variable_magic_data_api.t)
and [`variable_magic_set_api.t`](../../src/test/resources/unit/variable_magic_set_api.t).
