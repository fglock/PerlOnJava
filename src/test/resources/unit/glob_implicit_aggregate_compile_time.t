use strict;
use warnings;
no strict 'vars';
use Test::More;

{
    local *g = \'value';
    is_deeply(*g{ARRAY}, [], 'a later package array assignment declares its slot at compile time');
    is_deeply(*g{HASH}, {}, 'a later package hash assignment declares its slot at compile time');
}
{
    local *g;
    ok(!defined *g{ARRAY} && !defined *g{HASH}, 'bare local still hides compiled aggregate slots');
}
{
    local *unreferenced = \'value';
    ok(!defined *unreferenced{ARRAY} && !defined *unreferenced{HASH},
        'glob inspection alone does not declare aggregate slots');
}

sub assign_later {
    @g = ('later');
    %g = (after => 'later');
}
assign_later();
is_deeply(*g{ARRAY}, ['later'], 'the array assignment writes to the declared package slot');
is_deeply(*g{HASH}, {after => 'later'}, 'the hash assignment writes to the declared package slot');

{
    local *top = \'value';
    is_deeply(*top{ARRAY}, [], 'a later file-level array assignment declares its slot');
    is_deeply(*top{HASH}, {}, 'a later file-level hash assignment declares its slot');
}
{
    local *elements = \'value';
    is_deeply(*elements{ARRAY}, [], 'a later package array element declares its slot');
    is_deeply(*elements{HASH}, {}, 'a later package hash element declares its slot');
}
@top = ('later');
%top = (after => 'later');
$elements[0] = 'later';
$elements{after} = 'later';

my $during_compile;
BEGIN {
    sub just_compile { @early = (); %early = (); }
    $during_compile = defined *early{ARRAY} && defined *early{HASH};
}
ok($during_compile, 'a following BEGIN sees already parsed package aggregate slots');


{
    my (@masked, %masked);
    @masked = ('lexical');
    %masked = (lexical => 1);
    ok(!defined *masked{ARRAY} && !defined *masked{HASH},
        'lexical aggregates do not materialize package slots');
}

sub aggregate_syntaxes {
    @{CompileSlotSyntax::items} = ();
    %{CompileSlotSyntax::table} = ();
    return $#CompileSlotSyntax::short;
}
ok(defined *CompileSlotSyntax::items{ARRAY}, 'a braced package array has its slot at parse time');
ok(defined *CompileSlotSyntax::table{HASH}, 'a braced package hash has its slot at parse time');
ok(defined *CompileSlotSyntax::short{ARRAY}, 'a last-index expression has its package array slot at parse time');

my $array_source = q{
    package CompileSlotStrict;
    { no strict 'vars'; sub mention_array { @unimported_array = (); } }
    use strict 'vars';
    @unimported_array = (1);
    1;
};
ok(!eval($array_source), 'an implicit array slot does not import it into a strict scope');
like($@, qr/Global symbol "\@unimported_array" requires explicit package name/,
    'strict diagnostics still identify the unimported array');
my $hash_source = q{
    package CompileSlotStrict;
    { no strict 'vars'; sub mention_hash { %unimported_hash = (); } }
    use strict 'vars';
    $unimported_hash{key} = 1;
    1;
};
ok(!eval($hash_source), 'an implicit hash slot does not import its elements into a strict scope');
like($@, qr/Global symbol "[%\$]unimported_hash" requires explicit package name/,
    'strict diagnostics still identify the unimported hash');

ok(eval(q{
    package CompileSlotImported;
    sub mention_qualified { @CompileSlotImported::later_array = (); %CompileSlotImported::later_hash = (); }
    1;
}), 'qualified names can be compiled without running the subroutine');
ok(!eval(q{ package CompileSlotImported; use strict 'vars'; @later_array = (); 1; }),
    'a qualified reference in a preceding eval does not import the bare array name');
ok(!eval(q{ package CompileSlotImported; use strict 'vars'; %later_hash = (); 1; }),
    'a qualified reference in a preceding eval does not import the bare hash name');
is(eval(q{
    package CompileSlotImported;
    use strict 'vars';
    our @later_array = (12);
    use vars qw(%later_hash);
    %later_hash = (value => 8);
    $later_array[0] + $later_hash{value};
}), 20, 'explicit declarations grant strict visibility to existing aggregate slots');

is(eval(q{
    package CompileSlotSource;
    our @items = (25);
    our %table = (key => 5);
    BEGIN {
        *CompileSlotTarget::items = \@items;
        *CompileSlotTarget::table = \%table;
    }
    package CompileSlotTarget;
    use strict 'vars';
    @items = (25);
    %table = (key => 5);
    $items[0] + $table{key};
}), 30, 'a compile-time typeglob import permits strict aggregate access');

done_testing;
