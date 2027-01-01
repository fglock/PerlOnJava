use strict;
use warnings;
use Test::More;
use File::Temp ();

# local() on a package scalar must reach every name in its glob alias group,
# including chained aliases and names re-aliased after the group was formed.
# UNIVERSAL::isa on a plain string must notice a package that appears after
# an earlier negative answer. Global destruction must still reach objects
# held only through stash values.

our ($Base, $Mid, $Leaf, $Other, $Solo);

{
    no warnings 'once';
    *Mid  = *Base;
    *Leaf = *Mid;    # chain: Leaf -> Mid -> Base
}

$Base = 'outer';
{
    local $Leaf = 'inner';
    is($Base, 'inner', 'local through chained alias reaches the canonical name');
    is($Mid,  'inner', 'local through chained alias reaches the intermediate name');
}
is($Base, 'outer', 'canonical name restored after chained local');
is($Leaf, 'outer', 'chained alias restored after local');

{
    local $Base = 'from canonical';
    is($Leaf, 'from canonical', 'local on the canonical name reaches chained aliases');
}
is($Mid, 'outer', 'intermediate alias restored after local on canonical name');

$Solo = 'solo';
{
    local $Solo = 'solo inner';
    is($Solo, 'solo inner', 'local on an unaliased scalar');
}
is($Solo, 'solo', 'unaliased scalar restored');

{
    no warnings 'once';
    *Leaf = *Other;    # re-alias Leaf away from the Base group
}
$Other = 'other';
{
    local $Base = 'group only';
    is($Leaf, 'other', 're-aliased name left the old group');
    is($Mid,  'group only', 'remaining alias still follows the group');
}
{
    local $Other = 'other inner';
    is($Leaf, 'other inner', 're-aliased name joined the new group');
}
is($Leaf, 'other', 're-aliased name restored');

{
    package Topic::Reader;
    sub read_topic { return $main::ARG }
}
{
    no warnings 'once';
    *main::ARG = *main::_;
}
for my $value (qw(a b)) {
    local $_ = "topic-$value";
    is(Topic::Reader::read_topic(), "topic-$value", 'local $_ is visible through *ARG alias');
}

ok(!UNIVERSAL::isa('Late::Package', 'Late::Base'), 'unknown package is not a subclass');
ok(!UNIVERSAL::isa('Late::Package', 'Late::Base'), 'repeated probe stays false');
eval q{
    package Late::Base; sub base_method { 1 }
    package Late::Package; our @ISA = ('Late::Base'); sub own_method { 1 }
    1;
} or die $@;
ok(UNIVERSAL::isa('Late::Package', 'Late::Base'), 'package defined after a negative probe is found');

ok(!UNIVERSAL::isa('Late::Plain', 'Late::Plain'), 'symbol-less string is not its own class');
eval q{ package Late::Plain; sub only_sub { 1 } 1 } or die $@;
ok(UNIVERSAL::isa('Late::Plain', 'Late::Plain'), 'string becomes a class once its package has a sub');

ok(!Late::Version->can('VERSION') || !defined(eval { Late::Version->VERSION }),
    'VERSION on an absent package is undef');
eval q{ package Late::Version; our $VERSION = '1.5'; 1 } or die $@;
is(Late::Version->VERSION, '1.5', 'VERSION found after the package appears');

my $destruction_script = <<'PERL';
package Tracked;
sub new { my ($class, $name) = @_; return bless { name => $name }, $class }
sub DESTROY { print "destroyed $_[0]{name}\n" }
package Holder;
use constant HELD => Tracked->new('constant');
package main;
our $global_object = Tracked->new('package scalar');
{
    no strict 'refs';
    my $object = Tracked->new('stash scalar ref');
    ${'Stash::Holder::'}{held} = \$object;
    ${'Stash::Holder::'}{list} = [ Tracked->new('stash array ref') ];
}
END { print "end\n" }
PERL
my ($script_fh, $script_path) = File::Temp::tempfile(SUFFIX => '.pl', UNLINK => 1);
print {$script_fh} $destruction_script;
close $script_fh;
my $output = `"$^X" "$script_path" 2>&1`;
my @lines = split /\n/, $output;
is($lines[0], 'end', 'objects survive until after END');
is_deeply([sort @lines[1 .. $#lines]],
    ['destroyed constant', 'destroyed package scalar',
     'destroyed stash array ref', 'destroyed stash scalar ref'],
    'global destruction reaches package scalars and stash values');

done_testing();
