package Syntax::Keyword::Try;

use strict;
use warnings;
our $VERSION = '0.32';

# PerlOnJava parses this syntax through the same AST and runtime path as Perl's
# core try feature. Keeping the pragma small also lets system Perl use its own
# implementation as the behavioral oracle.
sub import {
    shift;
    my (undef, $file, $line) = caller;
    for my $option (@_) {
        die "Syntax::Keyword::Try: unsupported import option $option at $file line $line.\n"
            unless $option eq 'try' || $option eq ':experimental'
                || $option eq ':experimental(typed)' || $option eq '-no_finally'
                || $option eq '-require_var';
    }
    Syntax::Keyword::Try::register_parser_keywords(@_);
    return;
}

sub unimport {
    shift;
    Syntax::Keyword::Try::unregister_parser_keywords(@_);
    return;
}

1;

__END__

=head1 NAME

Syntax::Keyword::Try - PerlOnJava compatibility provider for try/catch/finally

=head1 DESCRIPTION

Enables PerlOnJava's native C<try>, C<catch>, and C<finally> syntax for the
current lexical scope. The syntax is compiled to the shared try AST and works
with both execution backends. Ordered typed catches support C<isa> and C<=~>
predicates, and a C<finally> block may appear without a C<catch>. C<try do>
expressions are not provided. The C<:experimental> import option silences the
try warning; C<:experimental(typed)> enables typed catch imports;
C<-no_finally> rejects C<finally> clauses; and C<-require_var> requires a
variable in every C<catch>. The C<no> form removes the feature from the current
scope.

=cut
