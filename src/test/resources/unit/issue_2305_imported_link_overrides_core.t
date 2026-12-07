use strict;
use warnings;
use Test::More;

BEGIN { $INC{'Local/HTMLTags.pm'} = __FILE__ }

package Local::HTMLTags;
sub link (&) { return '<link />' }
sub import {
    no strict 'refs';
    my $caller = caller;
    *{"${caller}::link"} = \&link;
}

package main;
use Local::HTMLTags;

my $output = link { 1 };
is($output, '<link />', 'imported link tag takes precedence over CORE::link');

done_testing;
