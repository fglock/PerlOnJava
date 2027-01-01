use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

sub run_child {
    my ($code) = @_;
    my ($fh, $path) = tempfile(UNLINK => 1);
    print $fh $code;
    close $fh;
    my $out = `"$^X" "$path" 2>&1`;
    is($?, 0, 'child process exited cleanly');
    return $out;
}

# 1. Global destruction lifetime for all forms A..G and ref() checks
my $out = run_child(<<'END_CODE');
package Tracked;
sub new { my ($class, $name) = @_; return bless { name => $name }, $class }
sub DESTROY { print "destroyed $_[0]{name}\n" }
package main;
no strict 'refs';
print "-- A\n";
${'H::'}{a} = \ Tracked->new('A');
print "-- B\n";
${'H::'}{b} = Tracked->new('B');
print "-- C\n";
{ my $o = Tracked->new('C'); ${'H::'}{c} = \$o; }
print "-- D\n";
${'H::'}{d} = [ Tracked->new('D') ];
print "-- E\n";
$H::{e} = \ Tracked->new('E');
print "-- F\n";
our %plain; $plain{f} = \ Tracked->new('F');
print "-- G\n";
$H::{g} = \ Tracked->new('G');
print "G read: ", ${ $H::{g} }->{name}, "\n";
print "ref_a=", ref($H::{a}), " ref_b=", ref($H::{b}), " ref_d=", ref($H::{d}), "\n";
print "-- end\n";
END { print "END\n" }
END_CODE

my ($before_end, $after_end) = split(/^END\n/m, $out, 2);
ok(defined $after_end, 'END block ran');
unlike($before_end, qr/destroyed /, 'no DESTROY before END');
like($before_end, qr/^G read: G$/m, 'G is readable after assignment');
like($before_end, qr/^ref_a=REF ref_b=Tracked ref_d=ARRAY$/m, 'ref() matches Perl');

for my $name (qw(A B C D E F G)) {
    my @hits = ($after_end =~ /^destroyed \Q$name\E$/mg);
    is(scalar(@hits), 1, "destroyed $name exactly once during global destruction");
}

# 2. Overwriting and deleting stash elements destroys the old referent immediately
my $mut_out = run_child(<<'END_CODE');
package Tracked;
sub new { my ($class, $name) = @_; return bless { name => $name }, $class }
sub DESTROY { print "destroyed $_[0]{name}\n" }
package main;
no strict 'refs';
${'M::'}{a} = \ Tracked->new('A1');
print "before overwrite a\n";
${'M::'}{a} = \ Tracked->new('A2');
print "after overwrite a\n";
delete ${'M::'}{a};
print "after delete a\n";

${'M::'}{b} = Tracked->new('B1');
print "before overwrite b\n";
${'M::'}{b} = Tracked->new('B2');
print "after overwrite b\n";
delete ${'M::'}{b};
print "after delete b\n";

$M::{s} = \123;
print "ref_s=", ref($M::{s}), "\n";
END { print "END\n" }
END_CODE

like($mut_out, qr/before overwrite a\ndestroyed A1\nafter overwrite a\ndestroyed A2\nafter delete a\n/,
    'scalar-ref stash entry destroys old referent on overwrite and delete');
like($mut_out, qr/before overwrite b\ndestroyed B1\nafter overwrite b\ndestroyed B2\nafter delete b\n/,
    'blessed-ref stash entry destroys old referent on overwrite and delete');
like($mut_out, qr/^ref_s=SCALAR$/m, 'ref() on scalar ref in stash returns SCALAR');

# 3. Localizing a FAKE glob in stash restores its compact stash value
{
    our $fake_sym_target = undef;
    $::{fake_gv_restore} = *fake_sym_target;
    my $inner = eval 'local *::fake_gv_restore = \"chuck"; $::fake_gv_restore';
    is($@, '', 'localizing FAKE glob in stash succeeds');
    is($inner, 'chuck', 'localized glob scalar value is visible inside scope');
    is(scalar $::{fake_gv_restore}, '*main::fake_sym_target',
        'localized FAKE glob value is restored after scope exit');
}

done_testing();
