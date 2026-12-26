use strict;
use warnings;
no warnings 'recursion';
use Test::More;
use File::Path qw(make_path);
use File::Temp qw(tempdir);

# Portable coverage for Perl-visible list and argument behavior from the
# native-only bigmem stack tests. It deliberately avoids XS APIs and huge data.

sub context_label { return wantarray ? 'list' : 'scalar' }
sub nested_context_label { return context_label() }

my @nested_context = nested_context_label();
is_deeply(\@nested_context, ['list'],
    'nested calls preserve list context');
is(nested_context_label(), 'scalar',
    'nested calls preserve scalar context');

sub bounded_values {
    my ($last) = @_;
    return 1 .. $last;
}

my @constructed = bounded_values(12);
is(scalar @constructed, 12, 'bounded list construction has the expected count');
is_deeply([@constructed[0, 5, -1, -3]], [1, 6, 12, 10],
    'list slices support positive and negative indexes after a sub call');

my ($first, @tail) = bounded_values(5);
is($first, 1, 'list assignment receives the first returned item');
is(scalar @tail, 4, 'list assignment receives the remaining item count');
is_deeply(\@tail, [2, 3, 4, 5], 'list assignment preserves returned values');

my @fields = split /,/, 'red,green,blue';
my $joined = join ':', grep { length($_) == 4 } @fields;
is($joined, 'blue', 'split, grep, and join compose over bounded values');
my @repeated = ('x', 'y') x 3;
is_deeply(\@repeated, [qw(x y x y x y)],
    'list repetition produces the expected bounded sequence');

sub argument_count { return scalar @_ }
sub nested_argument_count { return argument_count(@_) }
sub multiple_values { return ('left', 'middle', 'right') }
sub collect_nested_values {
    my ($tag, @values) = @_;
    return ($tag, scalar(@_), @values);
}

is(nested_argument_count(qw(a b c d)), 4,
    'ordinary subs observe the complete nested argument count');
my @nested_return = collect_nested_values('tag', multiple_values());
is_deeply(\@nested_return, ['tag', 4, qw(left middle right)],
    'nested multi-value return preserves arguments and item count');

my $root = tempdir(CLEANUP => 1);
make_path("$root/Issue1492");
open my $module, '>', "$root/Issue1492/StackProbe.pm" or die $!;
print {$module} <<'MODULE';
package Issue1492::StackProbe;
sub values { return qw(required-one required-two) }
1;
MODULE
close $module or die $!;

local @INC = ($root, @INC);
sub eval_and_require_while_active {
    my ($prefix, @values) = @_;
    my @evaluated = eval {
        require Issue1492::StackProbe;
        ($prefix, @values, Issue1492::StackProbe::values());
    };
    die $@ if $@;
    return @evaluated;
}

my @loaded_while_active = eval_and_require_while_active('active', qw(arg-a arg-b));
is_deeply(\@loaded_while_active,
    [qw(active arg-a arg-b required-one required-two)],
    'eval and require preserve active list and argument values');

sub bounded_recursive_failure {
    my ($depth) = @_;
    return bounded_recursive_failure($depth - 1) if $depth;
    die "bounded recursive failure\n";
}

my $recursive_result = eval {
    my @active = bounded_values(8);
    bounded_recursive_failure(48);
    1;
};
ok(!defined $recursive_result, 'bounded recursive failure is caught by eval');
like($@, qr/^bounded recursive failure\n\z/,
    'bounded recursive failure reports its controlled error');
is_deeply([bounded_values(3)], [1, 2, 3],
    'list values remain usable after recursive error unwinding');

done_testing();
