use strict;
use warnings;
use Test::More tests => 3;

BEGIN {
    $INC{'Local/DefaultImportProbe.pm'} = 1;
    package Local::DefaultImportProbe;
    our $calls = 0;
    *import = sub {
        $calls++;
        return if @_ > 1;
        my $caller = caller;
        no strict 'refs';
        *{"${caller}::default_import_probe"} = sub { 'default export' };
    };
}

use Local::DefaultImportProbe (($^O =~ /\A\z/)
    ? (unexpected => 'unreachable branch')
    : ()
);
use Local::DefaultImportProbe ();

is($Local::DefaultImportProbe::calls, 1,
    'an evaluated empty conditional list calls import while explicit () does not');
is(default_import_probe(), 'default export', 'the empty conditional list receives default exports');
ok(defined &default_import_probe, 'default export is installed in the caller package');
