package Issue2261Property;
use strict;
use warnings;

sub InHeaderChars {
    return "+utf8::Whitespace\n+utf8::Letter\n-utf8::Uppercase_Letter\n0030 0039\n005F\n002D 002E\n";
}

sub header_id {
    my $id = lc shift;
    $id =~ s/\p{^InHeaderChars}+//g;
    $id =~ s/\p{WhiteSpace}+$//;
    $id =~ s/\p{WhiteSpace}+/-/g;
    $id =~ s/\p{^InHeaderChars}+//g;
    return $id;
}

sub header_char { return $_[0] =~ /\A\p{InHeaderChars}\z/; }

sub unknown {
    my $subject = 'a';
    $subject =~ s/\p{InMissingHeaderProperty}/X/;
}

1;
