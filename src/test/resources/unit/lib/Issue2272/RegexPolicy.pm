package Issue2272::ReadonlyScalar;

sub TIESCALAR { my $value = $_[1]; bless \$value, $_[0] }
sub FETCH { ${ $_[0] } }
sub STORE { die 'read-only scalar' }

package Issue2272::RegexPolicy;

use strict;
use warnings;

my $MODULE_NAME_REGEX;
my $REGULAR_EXPRESSION_REGEX;
my $MODULES_REGEX;
BEGIN {
    tie $MODULE_NAME_REGEX, 'Issue2272::ReadonlyScalar',
            qr{ \b [[:alpha:]_] (?: (?: \w | :: )* \w )? \b }xms;
    tie $REGULAR_EXPRESSION_REGEX, 'Issue2272::ReadonlyScalar',
            qr{ [/] ( [^/]+ ) [/] }xms;
    tie $MODULES_REGEX, 'Issue2272::ReadonlyScalar',
            qr{ \A \s* (?: ( $MODULE_NAME_REGEX ) | $REGULAR_EXPRESSION_REGEX ) \s* }xms;
}

sub new {
    my ($class, $config_string) = @_;
    my $self = bless {}, $class;
    $self->_parse_modules($config_string);
    return $self;
}

sub _parse_modules {
    my ($self, $config_string) = @_;
    while ($config_string =~ s{ $MODULES_REGEX }{}xms) {
        my ($module, $regex_string) = ($1, $2);
        $self->_handle_module_specification($regex_string) if defined $regex_string;
    }
}

sub _handle_module_specification {
    my ($self, $regex_string) = @_;
    my $actual_regex;
    eval { $actual_regex = qr/$regex_string/; 1 } or die $@;
    $self->{regexes} ||= [];
    push @{ $self->{regexes} }, $actual_regex;
}

1;
