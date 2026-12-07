package Issue2341::DelayedIoApp;

use strict;
use warnings;
use Dancer2;

our $SOURCE_PATH;

get '/' => sub {
    open my $fh, '<', $SOURCE_PATH or die "open $SOURCE_PATH: $!";
    delayed {
        my $responder = $Dancer2::Core::Route::RESPONDER;
        my $res = $Dancer2::Core::Route::RESPONSE;
        return $responder->(
            [ $res->status, $res->headers_to_array, $fh ]
        );
    };
};

1;
