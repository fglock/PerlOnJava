use strict;
use warnings;
use Test::More;
use Data::Dumper;

my $source = q(${[1]});
my $pattern;
{
    no warnings 'regexp';
    $pattern = qr/$source/;
}

my $dump;
{
    local $Data::Dumper::Useperl = 1;
    $dump = Data::Dumper::Dumper($pattern);
}

my $restored;
my $eval_error;
{
    no strict 'vars';
    no warnings 'regexp';
    $restored = eval $dump;
    $eval_error = $@;
}

is($eval_error, '', 'dumped regexp with literal dereference syntax evaluates');
SKIP: {
    skip 'dumped regexp did not evaluate', 7 if $eval_error;

    isa_ok($restored, 'Regexp');
    is("$restored", "$pattern", 'dump and eval preserve the regexp');
    for my $subject ('', '$', '${[1]}', '1', 'foo') {
        is(!!($subject =~ $restored), !!($subject =~ $pattern),
            "dump and eval preserve matching for '$subject'");
    }
}

done_testing();
