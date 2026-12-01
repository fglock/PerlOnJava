use strict;
use warnings;
use Test::More;

if (!eval { require Object::Pad; 1 }) {
    plan skip_all => 'Object::Pad is not installed in system Perl';
}

my $source = <<'PERL';
use v5.18;
use warnings;
use Object::Pad 0.800;

class Test::ObjectPad::MethodSelfShadow {
    method redeclared {
        my $self = shift;
    }

}
1;
PERL

my $warnings = '';
my $compiled;
{
    local $SIG{__WARN__} = sub { $warnings .= join '', @_ };
    $compiled = eval $source;
}
ok($compiled, 'method with a local $self compiles') or diag $@;
is(scalar(() = $warnings =~ /"my" variable \$self masks earlier declaration in same scope/g), 1,
    'method-body $self redeclaration emits one shadow warning');
like($warnings, qr/at \(eval \d+\) line \d+\./,
    'method-body shadow warning keeps its eval source location');

done_testing();
