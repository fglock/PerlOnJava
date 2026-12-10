use strict;
use warnings;
use Test::More;

{
    package RegexScopeTie;
    sub TIESCALAR { bless {}, shift }
    sub FETCH { 'inner' =~ /(inner)/; return 4 }
}
{
    package RegexScopeOverload;
    use overload '+' => sub { 'overload' =~ /(overload)/; return 9 }, fallback => 1;
}
sub numeric { $_[0] + 1 }
sub pass_through { $_[0] }

tie my $tied, 'RegexScopeTie';
'outer' =~ /(outer)/;
is(numeric($tied), 5, 'tied argument is fetched');
is($1, 'outer', 'tied fetch preserves the caller match');
my $object = bless {}, 'RegexScopeOverload';
is(numeric($object), 9, 'numeric overload is invoked');
is($1, 'outer', 'overload preserves the caller match');
is(pass_through('value'), 'value', 'simple scalar return works');
is($1, 'outer', 'simple return preserves the caller match');

done_testing();
