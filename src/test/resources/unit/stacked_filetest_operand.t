use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);

my $dir = tempdir(CLEANUP => 1);
my $nonexistent = "$dir/nonexistent_test.log";

# Prime _ with an existing directory first
ok(-d $dir, 'tempdir exists and is a directory');

# Stacked file test on scalar variable (with postfix if) must test $nonexistent, not _
{
    my $is_dir = -d -w $nonexistent if $nonexistent;
    ok(!defined($is_dir), 'stacked -d -w on nonexistent scalar path under postfix if is undef');
}

# Stacked file test on stringifiable object (with postfix if)
{
    package StringPathObj;
    use overload q{""} => sub { ${$_[0]} }, fallback => 1;
    sub new { bless \(my $s = $_[1]), $_[0] }

    package main;
    my $obj = StringPathObj->new($nonexistent);
    -d $dir; # re-prime _
    my $is_dir = -d -w $obj if $obj;
    ok(!defined($is_dir), 'stacked -d -w on nonexistent stringifiable object under postfix if is undef');
}

# Stacked file test on an existing file (writable, not a directory)
{
    my $file = "$dir/existing.txt";
    open my $fh, '>', $file or die $!;
    print $fh "hello\n";
    close $fh;

    -d $dir; # re-prime _
    my $is_dir = -d -w $file if $file;
    ok(!$is_dir, 'stacked -d -w on existing writable file is false');
}

# Short-circuit: -r -w on unreadable/non-writable file should not evaluate second test on stale _
{
    my $file = "$dir/readonly.txt";
    open my $fh, '>', $file or die $!;
    print $fh "ro\n";
    close $fh;
    chmod 0444, $file;

    -d $dir; # re-prime _
    my $rw = -r -w $file;
    ok(!$rw, 'stacked -r -w on read-only file short-circuits to false');
}

done_testing();
