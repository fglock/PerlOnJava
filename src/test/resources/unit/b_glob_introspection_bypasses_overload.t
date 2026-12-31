use strict;
use warnings;
use B ();
use Scalar::Util qw(refaddr);
use Symbol qw(gensym);
use Test::More;

our $dereferenced = 0;
{
    package GlobIntrospectionOverload;
    use overload '*{}' => sub { ++$main::dereferenced; die 'explicit glob dereference' }, fallback => 1;
}
{
    package GlobIntrospectionTarget;
    our $handle;
}
my $glob = bless \*GlobIntrospectionTarget::handle, 'GlobIntrospectionOverload';
my $view = eval { B::svref_2object($glob) };
is($@, '', 'inspecting the glob referent does not invoke its overload');
isa_ok($view, 'B::GV');
if ($view) {
    is($view->NAME, 'handle', 'the actual referent supplies the glob name');
    is($view->STASH->NAME, 'GlobIntrospectionTarget', 'the referent supplies the package');
    is(refaddr($view->object_2svref), refaddr($glob), 'the B view retains the actual referent identity');
}
is($dereferenced, 0, 'introspection has no overload side effects');
my $name = eval { *{$glob}{NAME} };
like($@, qr/explicit glob dereference/, 'ordinary Perl dereference still invokes overload');
is($dereferenced, 1, 'direct overload ran exactly once');

my $generated = gensym;
my $generated_before = B::svref_2object($generated);
bless $generated, 'GlobIntrospectionOverload';
my $generated_after = eval { B::svref_2object($generated) };
is($@, '', 'generated glob introspection also bypasses overload');
isa_ok($generated_after, 'B::GV');
if ($generated_after) {
    is($generated_after->NAME, $generated_before->NAME, 'blessing preserves the generated glob name');
    is($generated_after->STASH->NAME, $generated_before->STASH->NAME, 'blessing preserves the generated glob package');
}
is($dereferenced, 1, 'generated glob inspection did not invoke overload');
done_testing;
