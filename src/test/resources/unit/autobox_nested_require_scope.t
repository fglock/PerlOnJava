use strict;
use warnings;
use File::Temp qw(tempfile);
use Test::More;

{
    package LocalBoxMethods;
    sub fetch { $_[0]->{$_[1]} }
}

our ($module_path, $load_error);
BEGIN {
    my ($module, $path) = tempfile(SUFFIX => '.pm', UNLINK => 1);
    print {$module} <<'MODULE';
package LocalNestedBox;
BEGIN {
    require autobox;
    autobox->import(HASH => 'LocalBoxMethods');
}
our $result = { key => 'nested' }->fetch('key');
1;
MODULE
    close $module or die "close nested module: $!";
    $module_path = $path;

    package LocalLoadBox;
    $INC{'LocalLoadBox.pm'} = __FILE__;
}
sub LocalLoadBox::import {
    eval { require $module_path };
    $load_error = $@;
}

{
    use LocalLoadBox;
    is($load_error, '', 'the nested module sees its own BEGIN import');
    is($LocalNestedBox::result, 'nested', 'nested autobox dispatch stays in the required module');
    my $caller = eval { { key => 'outer' }->fetch('key') };
    ok(!defined($caller) && $@ =~ /unblessed reference/,
        'nested BEGIN does not alter the enclosing module import scope');
}

done_testing;
