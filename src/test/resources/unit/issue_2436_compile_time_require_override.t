use strict;
use warnings;
use Test::More;

our @require_calls;
BEGIN {
    *CORE::GLOBAL::require = sub {
        push @require_calls, $_[0];
        return 1;
    };
    *Local::Widget::import = sub { };
}

use Local::Widget;
is_deeply(\@require_calls, ['Local/Widget.pm'],
    'ordinary use is routed through CORE::GLOBAL::require');
done_testing();
