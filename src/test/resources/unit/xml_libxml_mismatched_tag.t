use strict;
use warnings;
use Test::More;

BEGIN {
    eval { require XML::LibXML; 1 }
        or plan skip_all => 'XML::LibXML not installed';
}

my $parser = XML::LibXML->new;
eval { $parser->parse_string('<rsp><err></rsp>') };
like($@, qr/Opening and ending tag mismatch:\s*err/, 'parse_string normalizes mismatched-tag error to libxml2 format');

done_testing();
