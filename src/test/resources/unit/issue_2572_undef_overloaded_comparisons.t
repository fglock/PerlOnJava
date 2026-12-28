use strict;
use warnings;
use Test::More tests => 4;

{
    package Issue2572::UndefCompare;
    use overload
        '<=>' => sub { return undef },
        'cmp' => sub { return undef },
        fallback => 1;
}

my $object = bless {}, 'Issue2572::UndefCompare';
ok(!defined($object <=> 1), 'overloaded spaceship preserves undef with object on the left');
ok(!defined(1 <=> $object), 'overloaded spaceship preserves undef with object on the right');
ok(!defined($object cmp 'value'), 'overloaded cmp preserves undef with object on the left');
ok(!defined('value' cmp $object), 'overloaded cmp preserves undef with object on the right');
