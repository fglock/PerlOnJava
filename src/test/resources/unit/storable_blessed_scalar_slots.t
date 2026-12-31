use strict;
use warnings;
use File::Spec;
use File::Temp qw(tempdir);
use Scalar::Util qw(blessed refaddr reftype);
use Storable qw(nfreeze nstore retrieve thaw);
use Test::More;

sub graph {
    my $payload = bless { key => 'payload' }, 'Example::Payload';
    my $first = bless \$payload, 'Example::Slot';
    my $another_value = $payload;
    my $second = bless \$another_value, 'Example::Slot';
    my $text = 'plain scalar';
    my $text_slot = bless \$text, 'Example::Slot';
    my $array = [7, 8];
    my $array_slot = bless \$array, 'Example::Slot';
    return [$first, $first, $second, $payload, $text_slot, $array_slot, $array];
}

sub contents {
    my ($slot) = @_;
    my $type = reftype($slot) // '';
    return $type eq 'REF' || $type eq 'SCALAR' ? $$slot : undef;
}

sub check_graph {
    my ($copy, $mode) = @_;
    my ($first, $duplicate, $second, $payload, $text_slot, $array_slot, $array)
        = (ref($copy) eq 'ARRAY' ? @$copy : ());

    is(blessed($first), 'Example::Slot', "$mode keeps the slot class");
    is(reftype($first), 'REF', "$mode keeps the scalar reference level");
    is(blessed(contents($first)), 'Example::Payload', "$mode keeps the nested class");
    is(ref($payload) eq 'Example::Payload' ? $payload->{key} : undef, 'payload',
        "$mode keeps the nested value");
    is(refaddr($first), refaddr($duplicate), "$mode preserves shared slot identity");
    is(blessed($second), 'Example::Slot', "$mode resolves the indexed slot class");
    isnt(refaddr($first), refaddr($second), "$mode keeps distinct slots distinct");
    is(refaddr(contents($first)), refaddr($payload), "$mode preserves shared payload identity");
    is(refaddr(contents($second)), refaddr($payload), "$mode reuses the payload across slots");
    is(reftype($text_slot), 'SCALAR', "$mode keeps a slot holding a plain scalar");
    is(contents($text_slot), 'plain scalar', "$mode keeps the plain scalar value");
    is_deeply(contents($array_slot), [7, 8], "$mode keeps a slot holding an unblessed reference");
    is(refaddr(contents($array_slot)), refaddr($array), "$mode preserves the unblessed reference identity");
}

my $tmp = tempdir(CLEANUP => 1);
my $fixture = File::Spec->catfile($tmp, 'native.pst');
my $hex = join '', <DATA>;
$hex =~ s/\s+//g;
open my $out, '>:raw', $fixture or die "open $fixture: $!";
print {$out} pack('H*', $hex);
close $out or die "close $fixture: $!";
check_graph(retrieve($fixture), 'standard Perl fixture');

my $roundtrip = File::Spec->catfile($tmp, 'roundtrip.pst');
nstore(graph(), $roundtrip) or die 'nstore failed';
check_graph(retrieve($roundtrip), 'nstore/retrieve');
check_graph(thaw(nfreeze(graph())), 'nfreeze/thaw');

done_testing;

# Produced by Perl 5.42.2 with Storable::nstore(graph(), $fixture).
__DATA__
70737430050b020000000704110d4578616d706c653a3a536c6f74041110
4578616d706c653a3a5061796c6f616403000000010a077061796c6f6164
000000036b65790400000000020412000400000000030400000000030412
000a0c706c61696e207363616c6172041200040200000002088708880400
0000000d
