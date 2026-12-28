use strict;
use warnings;
use B::Deparse ();
use PadWalker qw(closed_over);
use Test::More;

{
    package Local::CallDeparse;
    use parent 'B::Deparse';

    sub padname {
        my ($self, $index) = @_;
        return '$rewired' if $index == $self->{capture_index};
        return $self->SUPER::padname($index);
    }
}

my $runner = sub { "outer:$_[0]" };
my $closure = sub {
    my $initial = $runner->("sample");
    {
        my $runner = sub { "inner:$_[0]" };
        return $initial . $runner->("quoted ' text") . "\$runner";
    }
};
my $deparser = B::Deparse->new('-si2');
my $body = $deparser->coderef2text($closure);
like($body, qr/\&\$runner\('sample'\)/, 'a direct scalar call and its printable argument use canonical spelling');
like($body, qr/\&\$runner\(q\[quoted ' text\]\)/, 'an apostrophe in printable text uses a balanced quote');
like($body, qr/'\$runner'/, 'an escaped sigil stays literal');
my $restored = eval 'sub ' . $body;
ok($restored, 'canonical output recompiles') or diag $@;
is($restored && $restored->(), $closure->(), 'canonical output preserves both bindings');

my ($by_name, $by_index) = closed_over($closure);
my ($index) = grep { $by_index->{$_} == $by_name->{'$runner'} } keys %$by_index;
ok(defined $index, 'the outer callable has an indexed capture');
my $renamer = Local::CallDeparse->new('-si2');
$renamer->{capture_index} = $index;
my $renamed = $renamer->coderef2text($closure);
like($renamed, qr/\&\$rewired\('sample'\)/, 'the call spelling and capture rename compose at original offsets');
like($renamed, qr/\&\$runner\(q\[quoted ' text\]\)/, 'the inner call keeps its shadowing name');
my $rewired = sub { "new:$_[0]" };
my $renamed_code = eval 'sub ' . $renamed;
is($renamed_code && $renamed_code->(), q{new:sampleinner:quoted ' text$runner},
    'capture rewriting preserves shadowing and literal sigils');

{
    package Local::CallTarget;
    sub describe { $_[1] }
}
my $target = bless {}, 'Local::CallTarget';
my $method = sub { $target->describe("value\t$runner") };
my $method_body = $deparser->coderef2text($method);
like($method_body, qr/\$target->describe/, 'method dispatch keeps its invocant');
my $restored_method = eval 'sub ' . $method_body;
is($restored_method && $restored_method->(), $method->(),
    'interpolation and control characters survive deparsing');

sub named_call_output { print $runner->("named") }
my $named_body = $deparser->coderef2text(\&named_call_output);
like($named_body, qr/print \&\$runner\('named'\)/,
    'an uncalled named subroutine retains canonical call and string source');

done_testing;
