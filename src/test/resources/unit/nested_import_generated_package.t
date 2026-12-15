use strict; use warnings; use Test::More tests => 4; BEGIN {
    package MiniException;
    sub import {
        my $class=shift;
        my %classes=@_;
        for my $subclass (sort { length($a) <=> length($b) } keys %classes) {
            $class->_make_subclass(subclass => $subclass, def => $classes{$subclass});
        }
    }
    sub _make_subclass {
        my $class=shift; my %p=@_;
        my $subclass=$p{subclass}; my $def=$p{def};
        my $isa=$def->{isa} || 'MiniException::Base';
        my $desc=$def->{description};
        my $code="package $subclass;\nuse base qw($isa);\nour \$VERSION = '1.45';\n1;\nsub description { return '$desc'; }\n";
        eval $code; die $@ if $@;
    }
    package MiniException::Base; our $VERSION=1; sub description {'generic'}
    $INC{'MiniException.pm'}=1;
}
{ package NestedEvalParent::Middle::Child; our $VERSION = '1.156'; }
my @warnings;
my %source = (
 'NestedEvalParent/Middle.pm' => q{package NestedEvalParent::Middle; our $VERSION = '1.156'; use NestedEvalOther; use MiniException 'NestedEvalParent::Middle' => { isa => 'NestedEvalParent', description => 'middle' }; 1;},
 'NestedEvalOther.pm' => q{package NestedEvalOther; our $VERSION = '1.156'; use MiniException 'NestedEvalOther' => { description => 'other' }; 1;},
 'NestedEvalParent.pm' => q{package NestedEvalParent; our $VERSION = '1.156'; use MiniException 'NestedEvalParent' => { description => 'parent' }; 1;},
);
local @INC = (sub { my ($hook,$file)=@_; return unless exists $source{$file}; open my $fh, '<', \$source{$file} or die $!; return $fh; }, @INC);
{ local $SIG{__WARN__} = sub { push @warnings, @_ }; MiniException->import('NestedEvalParent::Middle::Child' => { isa => 'NestedEvalParent::Middle', description => 'child', alias => 'throw_child' }); }
is(NestedEvalParent->description, 'parent', 'parent description');
is(NestedEvalParent::Middle->description, 'middle', 'middle description');
is(NestedEvalParent::Middle::Child->description, 'child', 'child description');
is_deeply(\@warnings, [], 'nested eval class definitions produce no warning');
