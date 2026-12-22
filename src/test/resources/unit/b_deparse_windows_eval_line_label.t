use strict;
use warnings;
use Test::More;
use B::Deparse;

my $source = <<'EVAL';
#line 1 "(eval in cmp_ok) D:\a\PerlOnJava\build\resources\test\unit\b_deparse_windows_eval_line_label.t"
sub { $_[0] + 1 }
EVAL

my $code = eval $source;
is($@, '', 'eval with a Windows caller label compiles');
ok(ref($code) eq 'CODE', 'eval returns the anonymous subroutine');

my $deparsed = B::Deparse->new->coderef2text($code);
like($deparsed, qr/\$_\[0\]\s*\+\s*1/, 'B::Deparse handles the virtual eval source label');

done_testing();
