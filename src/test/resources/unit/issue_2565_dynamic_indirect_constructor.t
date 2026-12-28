use strict;
use warnings;
use Test::More tests => 2;

{
    package Issue2565::Caller;
    sub new {
        my $storage_name = 'Issue2565::Storage::RAM';
        my $del_marker = 'x';
        my $flags = { table => 'data' };
        return new $storage_name({ del_marker => $del_marker, %$flags });
    }
}
{
    package Issue2565::Storage::RAM;
    sub new {
        my ($class, $args) = @_;
        return bless $args, $class;
    }
}

my $storage = Issue2565::Caller::new();
is(ref($storage), 'Issue2565::Storage::RAM', 'dynamic indirect constructor blesses the class');
is($storage->{del_marker}, 'x', 'dynamic indirect constructor passes merged flags');
