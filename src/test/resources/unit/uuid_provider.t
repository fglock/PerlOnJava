use strict;
use warnings;
use Test::More;
use File::Temp 'tempdir';

BEGIN {
    if (!eval { require UUID; 1 }) {
        die $@ if $^X =~ m{(?:^|[\\/])jperl(?:\.bat|-exec)?\z};
        plan skip_all => 'UUID 0.39 or later is required on standard Perl';
    }
    UUID->import(':all');
}

my $x;
is(parse("6BA7B810-9DAD-11D1-80B4-00C04FD430C8", $x), 0, 'parse canonical upper case');
is(unpack('H*', $x), '6ba7b8109dad11d180b400c04fd430c8', 'wire format is big endian');
is(parse('6b-9dad-11d1-80b4-00c04fd430c8', $x), -1, 'reject Java UUID abbreviated fields');
is(unpack('H*', $x), '6ba7b8109dad11d180b400c04fd430c8', 'failed parse does not mutate target');
is(version('bad'), -1, 'bad version sentinel');
is(variant('bad'), 0, 'bad variant sentinel');
is(variant($x), 1, 'RFC variant reports 1');
is(uuid3('DNS', 'www.example.org'), uuid3($x, 'www.example.org'), 'label and packed namespace agree');
is(uuid5('invalid', 'www.example.org'), uuid5('url', 'www.example.org'), 'invalid namespace falls back to URL');
is(uuid5('dns', "ab\0cd"), uuid5('dns', 'ab'), 'embedded NUL terminates upstream name');
is(uuid3('dns', 'www.example.org'), '0012416f-9eec-3ed4-a8b0-3bceecde1cd9', 'deterministic v3');
is(uuid5('dns', 'www.example.org'), '74738ff5-5367-5958-9aee-98fffdcd1876', 'deterministic v5');
my ($v1, $v7, $bad);
parse('00000000-0000-1000-8000-000000000000', $v1);
parse('00000000-0001-7000-8000-000000000000', $v7);
parse('00000000-0000-f000-c000-000000000000', $bad);
is(version($bad), 0, 'out of range version maps to zero');
is(variant($bad), 2, 'Microsoft variant maps to two');
is(time($v7), 0.001, 'v7 time is Unix seconds with millisecond precision');
is(compare($v7, $bad), -1, 'compare ranks variant before version');
is(compare($v1, $v7), -1, 'compare ranks version before UUID fields');
UUID->import(':mac=random');
is(substr(uuid1(), 24), substr(uuid6(), 24), 'v1 and v6 share the random node');
UUID->import(':mac=unique');
isnt(substr(uuid1(), 24), substr(uuid6(), 24), 'unique mode randomizes each node');
my $dir = tempdir(CLEANUP => 1);
my $file = "$dir/state.txt";
UUID->import(":persist=$file", ':defer=0.25');
is(UUID::_persist(), $file, 'persist stores path');
is(UUID::_defer(), 0.25, 'defer is queried as seconds');
UUID::_defer(0);
uuid7();
open my $fh, '<', $file or die $!;
like(<$fh>, qr/^clock: [[:xdigit:]]{4} tv: \d+ \d+ adj: \d+\s*$/, 'persistent clock state record');

for my $case (
    [\&generate_v0, \&uuid0, 0],
    [\&generate_time, \&uuid1, 1],
    [\&generate_v3, \&uuid3, 3, 'dns', 'www.example.org'],
    [\&generate_random, \&uuid4, 4],
    [\&generate_v5, \&uuid5, 5, 'dns', 'www.example.org'],
    [\&generate_v6, \&uuid6, 6],
    [\&generate_v7, \&uuid7, 7],
) {
    my ($generate, $generate_text, $expected, @args) = @$case;
    my ($binary, $reparsed, $upper, $lower);
    $generate->($binary, @args);
    is(length($binary), 16, "v$expected generator writes 16 bytes");
    is(version($binary), $expected, "v$expected generator sets version");
    is(parse($generate_text->(@args), $reparsed), 0, "v$expected text generator parses");
    is(version($reparsed), $expected, "v$expected text has correct version");
    unparse_upper($reparsed, $upper);
    unparse_lower($reparsed, $lower);
    is($upper, uc($lower), "v$expected format case");
    copy($binary, $reparsed);
    is($binary, $reparsed, "v$expected copy preserves binary value");
}
my $alias;
generate($alias);
is(version($alias), 4, 'generate is a v4 alias');
parse(uuid(), $alias);
is(version($alias), 4, 'uuid is a v4 alias');
clear($alias);
ok(is_null($alias), 'clear writes a null UUID');
copy($alias, 'invalid');
ok(is_null($alias), 'copy from invalid input also writes a null UUID');

my $future_file = "$dir/future.txt";
open my $future, '>', $future_file or die $!;
print {$future} "clock: 022a tv: 0000004102444800 00000000 adj: 00000000\n";
close $future or die $!;
UUID::_persist($future_file);
my ($seq) = uuid1() =~ /^.{19}([[:xdigit:]]{4})/;
is(hex($seq) & 0x3fff, 0x22b, 'persisted clock advances sequence after clock reset');

my $deferred_file = "$dir/deferred.txt";
UUID::_persist($deferred_file);
UUID::_defer(3600);
uuid7();
ok(!-e $deferred_file, 'recent generation defers creating the next state file');
UUID::_defer(0);
uuid7();
ok(-f $deferred_file, 'clearing deferral writes the next state file');

SKIP: {
    my $target = "$dir/target.txt";
    my $symlink = "$dir/link.txt";
    skip 'symlink unavailable on this filesystem', 1 unless eval { symlink($target, $symlink) };
    UUID::_persist($symlink);
    uuid1();
    ok(!-e $target, 'persistence does not follow a dangling symlink');
}

UUID::_persist(undef);
done_testing;
