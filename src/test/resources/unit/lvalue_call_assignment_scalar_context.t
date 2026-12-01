use strict;
use warnings;
use Test::More tests => 2;

{
    package Local::LvalueForm;
    our $last_context;

    sub page : lvalue { $_[0]->{page} }

    sub pages {
        $last_context = wantarray;
        return wantarray ? ({}, {}, {}) : 3;
    }
}

my $form = bless {}, 'Local::LvalueForm';
my $assigned = ($form->page = $form->pages);

is($Local::LvalueForm::last_context, '', 'lvalue-call assignment evaluates its RHS in scalar context');
is($assigned, 3, 'assignment receives the scalar RHS result');
