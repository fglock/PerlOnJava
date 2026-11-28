use strict;
use warnings;
use Test::More;
use lib 'src/main/perl/lib';
use I18N::LangTags::Detect ();

is($I18N::LangTags::Detect::VERSION, '1.06', 'exercise the bundled module version');

local @ENV{qw(HTTP_ACCEPT_LANGUAGE REQUEST_METHOD GATEWAY_INTERFACE LC_ALL LC_MESSAGES LANG)} = ();
local $ENV{LANGUAGE} = 'fr_CA:de_DE';

my @languages = I18N::LangTags::Detect::detect();
my $language = I18N::LangTags::Detect::detect();

is($language, 'fr-ca', 'scalar detect returns the preferred language');
is($languages[0], 'fr-ca', 'list detect retains its preferred language first');
ok(@languages > 1, 'list detect retains additional language preferences');

done_testing();
