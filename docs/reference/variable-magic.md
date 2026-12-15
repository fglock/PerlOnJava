# Variable::Magic compatibility

PerlOnJava includes a Java-backed subset of `Variable::Magic` for scalar
variables. It supports `wizard(data => $callback)`, `cast`, `getdata`, and
`dispell`. A data constructor runs in scalar context on the first cast and
receives a reference to the variable followed by the extra cast arguments.
Casting the same wizard again is idempotent and preserves the original data.

The current implementation does not run get, set, clear, free, copy, or local
callbacks. It also does not support array or hash variables, operation hooks,
or the module's capability constants. Requesting an unsupported wizard option
raises an explicit error. The implementation uses scalar-owned state so data
is retained with the target variable.

The project-owned regression is
[`variable_magic_data_api.t`](../../src/test/resources/unit/variable_magic_data_api.t).
