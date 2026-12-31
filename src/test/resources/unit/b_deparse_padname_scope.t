use strict;
use warnings;
use Test::More;
use B::Deparse ();
use PadWalker qw(closed_over);

{
    package Local::DeparseCapture;
    use parent 'B::Deparse';

    sub padname {
        my ($self, $index) = @_;
        return '$rewired' if $index == $self->{capture_index};
        return $self->SUPER::padname($index);
    }
}

my $captured = 7;
my $closure = sub {
    my $initial = "$captured";
    {
        my $captured = 9;
        $initial .= ':' . $captured;
    }
    return $initial . ':$captured';
};
my ($by_name, $by_index) = closed_over($closure);
my ($index) = grep { $by_index->{$_} == $by_name->{'$captured'} } keys %$by_index;
ok(defined $index, 'the outer capture has an indexed pad slot');
my $deparser = Local::DeparseCapture->new;
$deparser->{capture_index} = $index;
my $body = $deparser->coderef2text($closure);
my $restored = eval 'my $rewired = 42; sub ' . $body;
ok($restored, 'deparsed closure compiles with the renamed capture') or diag $@;
is($restored ? $restored->() : undef, '42:9:$captured',
    'deparse changes the interpolated capture and keeps the shadow and literal');
done_testing;
