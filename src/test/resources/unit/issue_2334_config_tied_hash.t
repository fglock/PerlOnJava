use strict;
use warnings;
use Test::More;
use Config;

my $config = tied(%Config::Config);
ok($config && ref($config) eq 'Config', 'Config exposes a tied Config object');
is($Config{archname}, $Config::Config{archname}, 'the imported hash aliases Config');
SKIP: {
    skip "Config is untied", 4 unless $config;
    my $original = $Config{archname};
    $config->{archname} = 'temporary-archname';
    is($Config{archname}, 'temporary-archname', 'a backing object override reaches imported Config');
    $config->{archname} = $original;
    is($Config{archname}, $original, 'the backing object can restore the value');
    ok(exists $Config{archname}, 'exists recognizes a Config key');
    ok(grep($_ eq 'archname', keys %Config), 'keys includes the Config key');
}

done_testing;
