use strict;
use warnings;
use Test::More;

{
    package Issue2596::Helper;
    sub read_scalar_named_data {
        my $__DATA__;
        open $__DATA__, '<', \"line1\nline2\n" or die $!;
        my $content = join '', <$__DATA__>;
        close $__DATA__;
        return $content;
    }
    sub still_compiled { return "ok" }
}

is(Issue2596::Helper::read_scalar_named_data(), "line1\nline2\n",
    '$__DATA__ is treated as an ordinary lexical scalar, not a __DATA__ source marker');
is(Issue2596::Helper::still_compiled(), 'ok',
    'code after $__DATA__ is still parsed and compiled');

my $data_line = <DATA>;
is($data_line, "data payload\n", 'real line-start __DATA__; marker still works');

done_testing();

__DATA__;
data payload
