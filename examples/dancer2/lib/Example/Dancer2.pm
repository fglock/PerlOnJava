package Example::Dancer2;

use strict;
use warnings;
use Dancer2;

get '/' => sub {
    return 'Hello from Dancer2 on PerlOnJava!';
};

get '/hello/:name' => sub {
    return 'Hello, ' . route_parameters->get('name') . '!';
};

true;
