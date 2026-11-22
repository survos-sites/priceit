<?php

declare(strict_types=1);

namespace App\Security;

use App\Repository\UserRepository;
use Symfony\Component\Security\Core\Exception\BadCredentialsException;
use Symfony\Component\Security\Core\Exception\UserNotFoundException;
use Symfony\Component\Security\Http\AccessToken\AccessTokenHandlerInterface;
use Symfony\Component\Security\Http\Authenticator\Passport\Badge\UserBadge;

/** Authenticates the native Stone Camera app on the stateless ^/api/stones firewall. */
final readonly class StoneAppTokenHandler implements AccessTokenHandlerInterface
{
    public function __construct(private StoneAppToken $tokens, private UserRepository $users)
    {
    }

    public function getUserBadgeFrom(#[\SensitiveParameter] string $accessToken): UserBadge
    {
        $id = $this->tokens->verify($accessToken) ?? throw new BadCredentialsException('Invalid app token. Pair the app again.');

        return new UserBadge((string) $id, fn (string $id) => $this->users->find((int) $id)
            ?? throw new UserNotFoundException('Paired user no longer exists.'));
    }
}
