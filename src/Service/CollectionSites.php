<?php

declare(strict_types=1);
namespace App\Service;

use Symfony\Component\HttpFoundation\Request;
use Symfony\Component\DependencyInjection\Attribute\Autowire;

final class CollectionSites
{
    public function __construct(
        #[Autowire('%inventoryit.base_domain%')]
        private readonly string $baseDomain,
    ) {
    }

    public const PROFILES = [
        'book' => ['name' => 'Books', 'description' => 'Scan. Beep. Next book.', 'detail' => 'Read ISBN barcodes, identify editions, and attach cover or condition photos to each physical copy.', 'note' => 'Inventory and photos are saved in this browser. Export to keep a portable copy. Book lookup needs a connection.'],
        'stone' => ['name' => 'Gravestones', 'description' => 'Walk the rows. Photograph each stone. Keep every detail together.', 'detail' => 'Continuous capture with required GPS. Link additional views to the previous stone without closing the camera.', 'note' => 'Captures upload to SSAI when connected, retaining local copies until storage is confirmed. OCR and marker resolution are separate steps.'],
        'medical' => ['name' => 'Medical loan closet', 'description' => 'Turn equipment photos into a useful collection.', 'detail' => 'Photograph the item and its label, add notes, then review the identification before saving.', 'note' => 'Review suggestions before saving. Saving does not certify readiness to lend.'],
        'garage-sale' => ['name' => 'Garage sale', 'description' => 'Photograph your items. Find a starting price.', 'detail' => 'Capture photos and notes, then review suggested descriptions and local sale prices.', 'note' => 'AI suggestions are starting points for your review.'],
        'resale' => ['name' => 'Resale', 'description' => 'Capture the details that make an online listing useful.', 'detail' => 'Photograph an item, its markings and condition for an online resale suggestion.', 'note' => 'Review descriptions and prices before listing.'],
    ];

    /** The hostname is authoritative; query/form parameters cannot switch its profile. */
    public function profileFor(Request $request): ?string
    {
        $host = $request->getHost();
        foreach (array_keys(self::PROFILES) as $profile) {
            $public = $profile === 'stone' ? 'gravestone' : $profile;
            if (in_array($host, [$public.'.'.$this->baseDomain, $profile.'.iit.wip', $profile.'--iit.survos.org'], true)) {
                return $profile;
            }
        }
        return null;
    }

    public function appPath(string $profile): string
    {
        return '/sites/'.$profile.'/app';
    }

    public function all(Request $request): array
    {
        $local = str_ends_with($request->getHost(), '.wip') || in_array($request->getHost(), ['localhost', '127.0.0.1'], true);
        $development = $local || str_ends_with($request->getHost(), '--iit.survos.org');
        $sites = [];
        foreach (self::PROFILES as $profile => $info) {
            $path = '/sites/'.$profile;
            $subdomain = $profile === 'stone' ? 'gravestone' : $profile;
            $publicUrl = 'https://'.$subdomain.'.'.$this->baseDomain;
            $phoneBase = $development ? 'https://'.$profile.'--iit.survos.org' : $publicUrl;
            $sites[$profile] = $info + [
                'profile' => $profile,
                'siteUrl' => $local ? 'https://'.$profile.'.iit.wip/' : $phoneBase.'/',
                'appUrl' => $path.'/app?embedded=1',
                'phoneUrl' => $phoneBase.'/app',
            ];
        }
        return $sites;
    }
}
