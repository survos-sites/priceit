<?php

declare(strict_types=1);

namespace App\Security;

use App\Entity\User;
use Symfony\Component\DependencyInjection\Attribute\Autowire;

/**
 * Stateless bearer token for the native Stone Camera app: "sc1.{userId}.{hmac}".
 *
 * Nothing is stored, so pairing a phone needs no migration. To revoke every paired
 * phone at once, bump VERSION (or change kernel.secret).
 */
final readonly class StoneAppToken
{
    private const VERSION = '1';

    public function __construct(
        #[Autowire('%kernel.secret%')] private string $secret,
    ) {
    }

    public function issue(User $user): string
    {
        $id = (string) $user->getId();

        return 'sc1.'.$id.'.'.$this->sign($id);
    }

    /** @return int|null the user id, or null when the token is not one we signed */
    public function verify(string $token): ?int
    {
        if (!preg_match('/^sc1\.(\d{1,18})\.([A-Za-z0-9_-]{43})$/', $token, $m)) {
            return null;
        }

        return hash_equals($this->sign($m[1]), $m[2]) ? (int) $m[1] : null;
    }

    private function sign(string $id): string
    {
        $mac = hash_hmac('sha256', 'stone-app:'.self::VERSION.':'.$id, $this->secret, true);

        return rtrim(strtr(base64_encode($mac), '+/', '-_'), '=');
    }
}
