BEGIN {
    no strict 'refs';
    *Internals::jperl_mark_pseudo_constant = sub {}
        unless defined &Internals::jperl_mark_pseudo_constant;
}

use strict;
use warnings;
use Test::More;
use Net::Pcap qw(:functions :datalink);

ok(defined &datalink, 'functions tag exports datalink');
ok(defined &set_datalink, 'functions tag exports set_datalink');
is(DLT_EN10MB, 1, 'datalink tag exports DLT_EN10MB');
is(DLT_IEEE802_11, 105, 'datalink tag exports DLT_IEEE802_11');

done_testing();
