use strict;
no warnings 'void';
use Test::More;
use B::Deparse;

my $default = B::Deparse->new;
my $custom = B::Deparse->new(q(-sCi2v'omitted'.));
my $void_comma = sub {
    print('first'), 'discarded';
    print qq(\"quoted\"\n);
};
like($default->coderef2text($void_comma), qr/print\('first'\), '\?\?\?';/,
    'the default style marks a discarded comma operand');
like($custom->coderef2text($void_comma), qr/print\('first'\), 'omitted';/,
    'a configured style supplies the discarded constant spelling');
like($custom->coderef2text($void_comma), qr/print qq\["quoted"\\n\];/,
    'a constant double-quoted string uses a safe canonical delimiter');

my $tail_comma = sub { print('first'), 'returned' };
like($custom->coderef2text($tail_comma), qr/print\('first'\), 'returned';/,
    'a terminal comma operand remains part of the subroutine result');
my $pragma_tail = sub { print('first'), 'still returned'; use strict; };
like($custom->coderef2text($pragma_tail), qr/print\('first'\), 'still returned';/,
    'a trailing compile-time pragma does not discard the final result');
my $arguments = sub { my @items = ('first', 'second'); @items; };
like($custom->coderef2text($arguments), qr/\('first', 'second'\)/,
    'array-assignment operands retain their original values');
my $text = sub { 'print qq(\"quoted\"\n), discarded' };
my $rerun_text = eval 'sub ' . $custom->coderef2text($text);
is($rerun_text ? $rerun_text->() : undef, $text->(),
    'text resembling source syntax inside a literal is preserved verbatim');
my $interpolation = sub { my $who = shift; qq(\"$who\"\n); };
# coderef2text returns a body, which must be compiled as a sub for execution.
my $rerun = eval 'sub ' . $custom->coderef2text($interpolation);
ok($rerun, 'an interpolating literal stays valid Perl');
is($rerun ? $rerun->('value') : undef, "\"value\"\n",
    'deparsing preserves interpolation and escaped characters');
done_testing;
