package ExtUtils::CBuilder::Base;

use strict;
use warnings;
use Config ();

# PerlOnJava can use Java-backed XS replacements, but it cannot load native
# XS shared libraries. Report that capability directly instead of letting
# CBuilder compile and link a probe that can never be loaded.
if ($Config::Config{archname} =~ /^java-/) {
    no warnings qw(once redefine);
    *have_compiler = sub {
        my ($self, $is_cplusplus) = @_;
        my $flag = $is_cplusplus ? 'have_cxx' : 'have_cc';
        return $self->{$flag} if defined $self->{$flag};
        return $self->{$flag} = 0;
    };
}

1;
