use strict;
use warnings;
no warnings 'utf8';
use Test::More;

# A character whose full case fold is "ss" (U+00DF, U+1E9E) stands in for
# exactly two "s" characters.  It must not match a pattern that needs a third,
# and it must match when it replaces any two adjacent "s" of a longer run,
# including when the "s" atoms are separate groups or classes.  Expected
# results were generated with a Perl whose rules match the PerlOnJava
# implementation target and are identical on Perl 5.42.

my %sharp = (DF => "\x{DF}", '1E9E' => "\x{1E9E}");
my @subject_names = qw(
    DF
    sDF
    DFs
    DFDF
    sDFs
    ssDF
    DFss
    1E9E
    s1E9E
    1E9Es
    1E9E1E9E
    s1E9Es
    ss1E9E
    1E9Ess
    sss
    ssss
);

sub subject {
    my ($name) = @_;
    my $value;
    if ($name =~ /^(s*)(DF|1E9E)(s*)\z/) {
        $value = $1 . $sharp{$2} . $3;
    } elsif ($name =~ /^(DF|1E9E)\1\z/) {
        $value = $sharp{$1} x 2;
    } else {
        $value = $name;
    }
    utf8::upgrade($value);
    return $value;
}

# Matches Perl accepts but PerlOnJava still misses: a folded pair that straddles
# two separate atoms, such as the first "s" and a following [s] or group.  The
# Also listed: s(?:ss), where PerlOnJava matches a folded pair that perl keeps
# apart at the group boundary.  One character standing in for a longer run of
# atoms is fixed above.
my %known_gap = map { $_ => 1 } (
    '^s(?:ss)$|iu|DFs',
    '^s(?:ss)$|iu|1E9Es',
    '^(?:s)(?:s)(?:s)(?:s)$|i|1E9E1E9E',
    '^(?:s)(?:s)(?:s)(?:s)$|i|DFDF',
    '^(?:s)(?:s)(?:s)(?:s)$|i|ss1E9E',
    '^(?:s)(?:s)(?:s)(?:s)$|i|ssDF',
    '^(?:s)(?:s)(?:s)(?:s)$|iu|1E9E1E9E',
    '^(?:s)(?:s)(?:s)(?:s)$|iu|DFDF',
    '^(?:s)(?:s)(?:s)(?:s)$|iu|ss1E9E',
    '^(?:s)(?:s)(?:s)(?:s)$|iu|ssDF',
    '^(?:ss)s$|i|s1E9E',
    '^(?:ss)s$|i|sDF',
    '^s(?:ss)$|i|1E9Es',
    '^s(?:ss)$|i|DFs',
    '^s[s]s$|i|1E9Es',
    '^s[s]s$|i|DFs',
    '^s[s]s$|iu|1E9Es',
    '^s[s]s$|iu|DFs',
    '^ss(?:s)(?:s)$|i|s1E9Es',
    '^ss(?:s)(?:s)$|i|sDFs',
);

my @cases = (
    ['^sss$', 'iu', '0110000011000010'],
    ['^ssss$', 'iu', '0001111000111101'],
    ['^(?:s)(?:s)(?:s)$', 'iu', '0110000011000010'],
    ['^s(?:ss)$', 'iu', '0100000010000010'],
    ['^(?:ss)s$', 'iu', '0010000001000010'],
    ['^(?:s)(?:s)(?:s)(?:s)$', 'iu', '0001111000111101'],
    ['^[s][s][s]$', 'iu', '0110000011000010'],
    ['^s[s]s$', 'iu', '0110000011000010'],
    ['^ss(?:s)(?:s)$', 'iu', '0001011000101101'],
    ['^sss$', 'i', '0110000011000010'],
    ['^ssss$', 'i', '0001111000111101'],
    ['^(?:s)(?:s)(?:s)$', 'i', '0110000011000010'],
    ['^s(?:ss)$', 'i', '0110000011000010'],
    ['^(?:ss)s$', 'i', '0110000011000010'],
    ['^(?:s)(?:s)(?:s)(?:s)$', 'i', '0001111000111101'],
    ['^[s][s][s]$', 'i', '0110000011000010'],
    ['^s[s]s$', 'i', '0110000011000010'],
    ['^ss(?:s)(?:s)$', 'i', '0001111000111101'],
    ['^sss$', 'iaa', '0000000000000010'],
    ['^ssss$', 'iaa', '0000000000000001'],
    ['^(?:s)(?:s)(?:s)$', 'iaa', '0000000000000010'],
    ['^s(?:ss)$', 'iaa', '0000000000000010'],
    ['^(?:ss)s$', 'iaa', '0000000000000010'],
    ['^(?:s)(?:s)(?:s)(?:s)$', 'iaa', '0000000000000001'],
    ['^[s][s][s]$', 'iaa', '0000000000000010'],
    ['^s[s]s$', 'iaa', '0000000000000010'],
    ['^ss(?:s)(?:s)$', 'iaa', '0000000000000001'],
);

plan tests => scalar(@cases) * scalar(@subject_names);

for my $case (@cases) {
    my ($pattern, $modifiers, $expected) = @$case;
    my $regex = eval "qr/$pattern/$modifiers" or die $@;
    for my $index (0 .. $#subject_names) {
        my $name = $subject_names[$index];
        my $want = substr($expected, $index, 1);
        my $got = subject($name) =~ $regex ? 1 : 0;
        local $TODO = $known_gap{"$pattern|$modifiers|$name"}
            ? 'fold across separate atoms differs from perl' : undef;
        is($got, $want + 0, "/$pattern/$modifiers vs $name");
    }
}
